package org.open2352.player.ui.editor

import android.app.Activity
import android.content.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.*
import android.os.*
import android.view.*
import android.widget.*
import org.open2352.player.R
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.ui.TrackAdapter
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.overlay.CardHost

/** Owns the ephemeral editor; committed metadata remains exclusively in DiscAlbumSession. */
class AlbumEditor(
    private val context: Context,
    private val albumSession: DiscAlbumSession,
    private val rows: List<TrackAdapter.Row>,
    private val cardHost: CardHost,
    private val editScrim: View,
    private val editCard: View,
    private val mainHandler: Handler,
    private val accent: () -> Int,
    private val busy: () -> Boolean,
    private val launchDocument: (Intent) -> Unit,
    private val hideKeyboard: () -> Unit,
    private val toast: (String?) -> Unit,
    private val showCover: (Bitmap?) -> Unit,
    private val saved: (Boolean) -> Unit,
    private val refresh: () -> Unit = {}
) {
    private val editOrigin = IntArray(2)
    private val editFields: LinearLayout = editCard.findViewById(R.id.edit_fields)
    private val editTitle: TextView = editCard.findViewById(R.id.edit_title)
    private val editCancelBtn: TextView = editCard.findViewById(R.id.edit_cancel)
    private val editSaveBtn: TextView = editCard.findViewById(R.id.edit_save)
    private val editCoverBtn: TextView = editCard.findViewById(R.id.edit_cover)
    private var draftCover: ByteArray? = null
    private var editToc: Toc? = null
    private var editSession = 0
    private var pickerSession = 0
    private var coverLoading = false
    private var editKindTrack = false
    private var editIndex = -1
    private var destroyed = false
    private var buildingForm = false
    private val dirtyFields = mutableSetOf<String>()
    private val refreshButton: TextView = editCard.findViewById(R.id.edit_refresh)
    fun refreshLookupState() {
        refreshButton.isEnabled = !albumSession.metadataLoading
        refreshButton.setText(if (albumSession.metadataLoading) R.string.metadata_refreshing else R.string.metadata_refresh)
    }
    fun metadataChanged() {
        refreshLookupState()
        if (editToc !== albumSession.toc || !cardHost.isPresented(editScrim)) return
        val meta = albumSession.meta
        val values = if (editKindTrack) mapOf("title" to meta?.trackTitles?.getOrNull(editIndex),
            "artist" to albumSession.trackArtist(editIndex)) else mapOf("title" to meta?.album,
            "artist" to meta?.artist, "year" to meta?.year, "genre" to meta?.genre,
            "comment" to meta?.comment, "composer" to meta?.composer, "disc" to meta?.disc)
        buildingForm = true
        values.forEach { (key, value) -> if (key !in dirtyFields && value != null) findField(editFields, key)?.setText(value) }
        buildingForm = false
    }

    init {
        Fonts.bindMixed(editTitle, 500)
        for (button in listOf(editCancelBtn, editSaveBtn, editCoverBtn, refreshButton)) Fonts.bindMixed(button, 400)
        cardHost.registerForm(editScrim, editCard)
        var passiveIdentity: List<Any?>? = null
        fun identity(): List<Any?> = listOf(albumSession.toc, albumSession.albumName(),
            albumSession.meta?.year, albumSession.meta?.genre, albumSession.meta?.artist,
            albumSession.comment, albumSession.composer, albumSession.disc)
        cardHost.defaultAlbum(refresh = {
            if (!albumSession.discPresent || albumSession.toc == null || busy()) false
            else {
                val current = identity()
                if (current != passiveIdentity) {
                    if (editToc === albumSession.toc && cardHost.isPresented(editScrim)) metadataChanged()
                    else buildForm(false, -1)
                    passiveIdentity = current
                }
                true
            }
        }, provider = {
            if (albumSession.discPresent && albumSession.toc != null && !busy()) {
                buildForm(false, -1)
                passiveIdentity = identity()
                cardHost.showPassive(editScrim, editCard)
            }
        })
        refreshButton.setOnClickListener {
            if (!editKindTrack && !busy() && !albumSession.metadataLoading && editToc === albumSession.toc) refresh()
        }
        refreshLookupState()
        editCoverBtn.setOnClickListener { chooseCover() }
        editCancelBtn.setOnClickListener { close(null) }
        editSaveBtn.setOnClickListener { saveEdit() }
        editScrim.setOnClickListener { close(null) }
        editCard.isClickable = true
    }

    /** Value-only handoff for task4; identity validation remains the caller's responsibility. */
    data class Draft(val track: Boolean, val index: Int, val fields: Map<String, String>,
        val cover: ByteArray?, val explicit: Boolean, val focusedField: String? = null,
        val selectionStart: Int = 0, val selectionEnd: Int = 0, val dirty: Set<String> = fields.keys)

    fun captureDraft(): Draft? {
        if (!cardHost.isPresented(editScrim)) return null
        val fields = listOf("title", "artist", "year", "genre", "comment", "composer", "disc")
            .mapNotNull { key -> findField(editFields, key)?.let { key to it.text.toString() } }.toMap()
        val focused = editFields.findFocus() as? EditText
        return Draft(editKindTrack, editIndex, fields, draftCover?.clone(), !cardHost.isPassive(editScrim),
            focused?.tag as? String, focused?.selectionStart ?: 0, focused?.selectionEnd ?: 0, dirtyFields.toSet())
    }

    fun restoreDraft(draft: Draft, anchor: View?): Boolean {
        if (!albumSession.discPresent || albumSession.toc == null || busy()) return false
        if (draft.track && draft.index !in rows.indices) return false
        buildForm(draft.track, draft.index)
        buildingForm = true
        dirtyFields.addAll(draft.dirty)
        draft.fields.forEach { (key, value) -> if (key in draft.dirty) findField(editFields, key)?.setText(value) }
        buildingForm = false
        draftCover = draft.cover?.clone()
        val session = editSession
        val restoreFocus = Runnable {
            if (destroyed || session != editSession) return@Runnable
            draft.focusedField?.let { key -> findField(editFields, key)?.let { field ->
                if (field.isShown && field.requestFocus()) {
                    field.setSelection(draft.selectionStart.coerceIn(0, field.length()), draft.selectionEnd.coerceIn(0, field.length()))
                }
            } }
        }
        if (draft.explicit) cardHost.show(editScrim, editCard, anchor, editOrigin, restoreFocus)
        else {
            cardHost.showPassive(editScrim, editCard)
            restoreFocus.run()
        }
        return true
    }

    /** Retained import mailbox: application resolver/bytes only; never owns a destroyed View. */
    class CoverRequest internal constructor(val toc: Toc?) {
        internal var loading = false
        internal var completed = false
        internal var bytes: ByteArray? = null
        internal var observer: (() -> Unit)? = null
        internal fun deliver(value: ByteArray?) {
            loading = false; completed = true; bytes = value
            observer?.invoke()
        }
    }
    private var coverRequest: CoverRequest? = null
    fun captureCoverRequest(): CoverRequest? = coverRequest
    fun draftToc(): Toc? = editToc
    fun restoreCoverRequest(request: CoverRequest?) {
        if (request == null || request.toc !== editToc) return
        coverRequest = request
        pickerSession = editSession
        observeCover(request)
        coverLoading = request.loading
        editCoverBtn.isEnabled = !coverLoading
        editSaveBtn.isEnabled = !coverLoading
        if (request.completed) acceptCover(request)
    }
    private fun observeCover(request: CoverRequest) {
        request.observer = { acceptCover(request) }
    }
    private fun acceptCover(request: CoverRequest) {
        if (destroyed || request !== coverRequest || pickerSession != editSession) return
        coverLoading = false
        editCoverBtn.isEnabled = true; editSaveBtn.isEnabled = true
        if (request.toc !== albumSession.toc || !albumSession.discPresent) {
            toast(context.getString(R.string.toast_cover_disc_changed))
        } else if (request.bytes != null) {
            draftCover = request.bytes
            toast(context.getString(R.string.toast_cover_selected))
        } else toast(context.getString(R.string.toast_cover_failed))
        request.completed = false
    }
    fun onDestroyed() {
        destroyed = true
        coverRequest?.observer = null
    }

    fun handleBack(): Boolean {
        if (cardHost.collapseResident(editScrim)) return true
        if (!cardHost.anyVisible(editScrim)) return false
        editCancelBtn.performClick()
        return true
    }

    fun closeIfVisible() {
        if (cardHost.isPresented(editScrim)) {
            close(null)
        }
    }

    private fun chooseCover() {
        if (coverLoading ||
            editKindTrack ||
            editToc !== albumSession.toc ||
            !albumSession.discPresent
        ) {
            return
        }
        if (busy()) return
        cardHost.promote(editScrim)
        hideKeyboard()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "image/*"
        coverRequest?.observer = null
        coverRequest = CoverRequest(editToc).also { observeCover(it) }
        pickerSession = editSession
        try {
            launchDocument(intent)
        } catch (e: ActivityNotFoundException) {
            toast(context.getString(R.string.toast_cover_picker_missing))
        }
    }

    /** Main-thread picker route. Reject stale identity before touching loading state or Views. */
    fun onCoverResult(resultCode: Int, data: Intent?) {
        if (destroyed || resultCode != Activity.RESULT_OK ||
            data == null ||
            data.data == null ||
            pickerSession != editSession ||
            editToc !== albumSession.toc ||
            !albumSession.discPresent ||
            editKindTrack
        ) {
            return
        }
        val uri = data.data!!
        val resolver = context.applicationContext.contentResolver
        val request = coverRequest ?: return
        if (request.loading) return
        request.loading = true
        coverLoading = true
        editCoverBtn.isEnabled = false
        editSaveBtn.isEnabled = false
        toast(context.getString(R.string.toast_cover_loading))
        CoverImporter(open = { resolver.openInputStream(uri) }, main = mainHandler)
            .import(editSession, editToc) { _, _, result -> request.deliver(result) }
    }

    fun open(track: Boolean, index: Int, anchor: View?) {
        if (busy()) return
        present(track, index, anchor)
    }

    /** Stop has already cancelled/ended the rip session. Editing metadata is presentation only:
     * a draining worker may still hold its drive loan; this must not release or reuse it. */
    fun openAfterRipStop() {
        // Automatic return belongs only to BOOK; modal Stop must not open a new editor.
        if (cardHost.isResidentPresentation()) present(false, -1, null)
    }

    private fun present(track: Boolean, index: Int, anchor: View?) {
        if (!albumSession.discPresent) {
            toast(context.getString(R.string.toast_no_disc))
            return
        }
        if (track && (index < 0 || index >= rows.size)) return
        if (!track && cardHost.isPassive(editScrim)) {
            cardHost.show(editScrim, editCard, anchor, editOrigin, Runnable {})
            return
        }
        buildForm(track, index)
        hideKeyboard()
        cardHost.show(editScrim, editCard, anchor, editOrigin, Runnable {})
    }

    private fun buildForm(track: Boolean, index: Int) {
        buildingForm = true
        dirtyFields.clear()
        refreshButton.visibility = if (track) View.GONE else View.VISIBLE
        refreshLookupState()
        coverRequest?.observer = null
        coverRequest = null
        editSession++
        editToc = albumSession.toc
        draftCover = null
        coverLoading = false
        editSaveBtn.isEnabled = true
        editCoverBtn.isEnabled = true
        editCoverBtn.visibility = if (track) View.GONE else View.VISIBLE
        editKindTrack = track
        editIndex = index
        editTitle.setText(if (track) R.string.edit_track_title else R.string.edit_album_title)
        editFields.removeAllViews()
        if (track) {
            addField(R.string.field_title, rows[index].title, "title")
            addField(R.string.field_artist, albumSession.trackArtist(index) ?: "", "artist")
        } else {
            addField(R.string.field_album, albumSession.albumName(), "title")
            val split = LinearLayout(context)
            split.orientation = LinearLayout.HORIZONTAL
            val yearWrap = LinearLayout(context)
            yearWrap.orientation = LinearLayout.VERTICAL
            addFieldInto(yearWrap, R.string.field_year, albumSession.meta?.year ?: "", "year")
            split.addView(
                yearWrap,
                LinearLayout.LayoutParams(
                    ThemeUtils.dp(context, 96f),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            split.addView(View(context), LinearLayout.LayoutParams(ThemeUtils.dp(context, 16f), 1))
            val genreWrap = LinearLayout(context)
            genreWrap.orientation = LinearLayout.VERTICAL
            addFieldInto(genreWrap, R.string.field_genre, albumSession.meta?.genre ?: "", "genre")
            split.addView(genreWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            editFields.addView(split, fieldLayoutParams())
            addField(R.string.field_comment, albumSession.comment, "comment")
            addField(R.string.field_album_artist, albumSession.meta?.artist ?: "", "artist")
            addField(R.string.field_composer, albumSession.composer, "composer")
            addField(R.string.field_disc, albumSession.disc, "disc", ThemeUtils.dp(context, 96f))
        }
        buildingForm = false
    }

    private fun fieldLayoutParams(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.bottomMargin = ThemeUtils.dp(context, 14f)
        return lp
    }

    private fun addField(
        labelRes: Int,
        value: String?,
        key: String,
        widthPx: Int = 0
    ) {
        val wrap = LinearLayout(context)
        wrap.orientation = LinearLayout.VERTICAL
        addFieldInto(wrap, labelRes, value, key)
        val layoutParams = fieldLayoutParams()
        if (widthPx > 0) layoutParams.width = widthPx
        editFields.addView(wrap, layoutParams)
    }

    private fun addFieldInto(
        parent: LinearLayout,
        labelRes: Int,
        value: String?,
        key: String
    ) {
        val label = TextView(context)
        label.setText(labelRes)
        label.textSize = 12f
        label.setTextColor(ThemeUtils.themeColor(context, R.attr.cMuted))
        Fonts.bindMixed(label, 400)
        parent.addView(label)
        val input = EditText(context)
        input.setText(value)
        input.tag = key
        input.textSize = 16f
        input.setTextColor(ThemeUtils.themeColor(context, R.attr.cFg))
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!buildingForm) { dirtyFields.add(key); cardHost.promote(editScrim) }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        input.setSingleLine(true)
        Fonts.bindMixed(input, 400)
        input.minHeight = ThemeUtils.dp(context, 32f)
        input.setPadding(input.paddingLeft, input.paddingTop, input.paddingRight, ThemeUtils.dp(context, 4f))
        applyFieldBg(input, false)
        input.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            applyFieldBg(input, hasFocus)
            label.setTextColor(if (hasFocus) accent() else ThemeUtils.themeColor(context, R.attr.cMuted))
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = ThemeUtils.dp(context, 2f)
        parent.addView(input, lp)
    }
    private fun applyFieldBg(input: EditText, focused: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val shape = GradientDrawable()
            shape.shape = GradientDrawable.RECTANGLE
            shape.setStroke(
                if (focused) 2 else 1,
                if (focused) accent() else ThemeUtils.themeColor(context, R.attr.cMuted)
            )
            val layers = LayerDrawable(arrayOf<Drawable>(shape))
            val off = ThemeUtils.dp(context, if (focused) 3f else 2f)
            layers.setLayerInset(0, -off, -off, -off, 0)
            input.background = layers
        } else {
            input.setBackgroundResource(R.drawable.field_bg)
        }
    }
    fun refreshAccent() {
        editCancelBtn.setTextColor(accent())
        editSaveBtn.setTextColor(accent())
        editCoverBtn.setTextColor(accent())
        refreshButton.setTextColor(accent())
        if (editCard.visibility == View.VISIBLE) refreshFieldColors(editFields)
    }
    private fun refreshFieldColors(group: ViewGroup) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is EditText) {
                applyFieldBg(child, child.hasFocus())
                if (i > 0 && group.getChildAt(i - 1) is TextView) {
                    (group.getChildAt(i - 1) as TextView).setTextColor(
                        if (child.hasFocus()) accent() else ThemeUtils.themeColor(context, R.attr.cMuted)
                    )
                }
            } else if (child is ViewGroup) {
                refreshFieldColors(child)
            }
        }
    }
    private fun saveEdit() {
        if (busy()) return
        if (coverLoading) {
            toast(context.getString(R.string.toast_cover_loading))
            return
        }
        if (!albumSession.discPresent || editToc !== albumSession.toc) {
            toast(context.getString(R.string.toast_cover_disc_changed))
            close(null)
            return
        }
        albumSession.markManualFields(dirtyFields, if (editKindTrack) editIndex else null)
        val title = fieldValue("title")
        if (editKindTrack) {
            if (editIndex >= 0 && editIndex < rows.size) {
                if (title.isNotEmpty()) {
                    rows[editIndex].title = title
                }
                albumSession.updateTrack(editIndex, rows.size, title, fieldValue("artist"))
            }
            close(Runnable { saved(true) })
            return
        }
        albumSession.updateAlbum(
            title,
            fieldValue("year"),
            fieldValue("genre"),
            fieldValue("artist"),
            fieldValue("comment"),
            fieldValue("composer"),
            fieldValue("disc"),
            draftCover
        )
        if (albumSession.meta != null && draftCover != null) {
            showCover(BitmapFactory.decodeByteArray(draftCover, 0, draftCover!!.size))
        }
        close(Runnable { saved(false) })
    }
    private fun fieldValue(key: String): String {
        for (i in 0 until editFields.childCount) {
            val found = findField(editFields.getChildAt(i), key)
            if (found != null) return found.text.toString().trim { character -> character <= ' ' }
        }
        return ""
    }
    private fun findField(view: View, key: String): EditText? {
        if (view is EditText && key == view.tag) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findField(view.getChildAt(i), key)
                if (found != null) return found
            }
        }
        return null
    }
    /** Invalidate immediately; the render continuation still waits for reveal completion. */
    fun close(then: Runnable?) {
        coverRequest?.observer = null
        coverRequest = null
        editSession++
        draftCover = null
        coverLoading = false
        if (!cardHost.isPresented(editScrim)) {
            then?.run()
            return
        }
        hideKeyboard()
        cardHost.close(editScrim, editCard, editOrigin, then)
    }
}
