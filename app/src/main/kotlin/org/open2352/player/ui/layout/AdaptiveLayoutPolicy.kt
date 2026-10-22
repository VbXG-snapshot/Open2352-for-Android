package org.open2352.player.ui.layout

/**
 * Pure content-fit policy, independent of Android, device models, pixels and aspect ratio.
 *
 * Caller contract: pass the CURRENT window bounds in dp (pixels / density, NOT scaledDensity),
 * minus system-bar/display-cutout safe insets exactly once. Use the unoccluded window geometry,
 * never an adjustResize root's measured height, visible display frame, or IME-subtracted height.
 * IME visibility must not change these inputs: keyboard avoidance/scrolling is a separate concern.
 * Recalculate for real resize/rotation, safe-inset changes, density changes and font-scale changes.
 * Coordinates are relative to that safe content origin; caller adds its inset offset and converts
 * back to pixels, rounding shared column edges once. No hinge exclusion is inferred here.
 *
 * Design calibration (Open2352 Design Fold/index.html and fold-wide.html): both use 45:55 TOC /
 * player columns with 28dp inner insets. Their 873x963 and 990x700 frames INCLUDE 32dp status and
 * 28dp gesture areas, so reference content sizes are 873x903 and 990x640. These are calibration
 * examples, NOT model-specific breakpoints. BOOK needs a phone-style player plus a resident editor
 * preview; WIDE keeps only the dual-pane player and can shrink its cover vertically.
 */
object AdaptiveLayoutPolicy {
    enum class Mode { COMPACT, BOOK, WIDE }

    data class PaneBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    data class Layout(
        val mode: Mode,
        val player: PaneBounds,
        val tracks: PaneBounds? = null,
        val residentEditor: PaneBounds? = null
    )

    // TOC: 56 inset + 40 index + 4 gap + 16 selection reveal + 180 readable title
    // + 24 duration = 320. Player: native transport 48+16+44+16+44+100 = 268;
    // plus 56 inset = 324, rounded UP to 360 for separation/now-playing text.
    // These are outer pane minima, not arbitrary screen-width classes.
    private const val MIN_TRACKS_WIDTH = 320f
    private const val MIN_PLAYER_WIDTH = 360f
    private const val PREFERRED_TRACKS_FRACTION = 0.45f
    private const val INSET = 28f

    // Native activity_main.xml: top 68 + cover padding 30 + now 55 + seek margin 8
    // + seek 28 + elapsed 18 - elapsed margin 4 + transport 64 = 267dp, excluding cover.
    // Use native well padding 26, more conservative than the book HTML's 14dp.
    private const val BOOK_PLAYER_CHROME = 267f
    // Resident preview: 24 top + 24 title + 16 fields inset + 2*(16 label + 2 gap
    // + 32 input + 14 field margin) + 16 bottom allowance = 208dp. It is a minimum
    // visible preview (title and two field rows), NOT a claim that the entire album form fits.
    // Remaining fields / cover-change / save actions are reached by translating the WHOLE
    // natural-height card; this preview budget must never stretch it or scroll its fields.
    private const val MIN_EDITOR_PREVIEW = 208f
    private const val EDITOR_GAP = 16f

    // Wide HTML explicitly reserves 280dp around the square; require a useful 160dp cover
    // rather than allowing a positive but unusably tiny square. Thus minimum height is 440dp.
    private const val WIDE_PLAYER_CHROME = 280f
    private const val MIN_WIDE_COVER = 160f

    /**
     * [Layout.player] spans the whole content in COMPACT; tracks/editor are absent.
     * In dual-pane modes tracks are left, player right, both full height, sharing one edge.
     * BOOK's [Layout.residentEditor] is the visible region below the player stack, inside
     * the player column, not an additional third column or the full expanded editor bounds.
     * Zero-sized windows fall back to COMPACT; negative/non-finite sizes and invalid scales
     * are programmer errors. Smaller fonts never reduce touch targets or content minima.
     */
    fun calculate(contentWidthDp: Float, contentHeightDp: Float, fontScale: Float): Layout {
        require(contentWidthDp.isFinite() && contentWidthDp >= 0f)
        require(contentHeightDp.isFinite() && contentHeightDp >= 0f)
        require(fontScale.isFinite() && fontScale > 0f)
        val extraScale = (fontScale - 1f).coerceAtLeast(0f)
        // Scale text-bearing budgets, not fixed buttons/insets. TOC readable title 180;
        // player 160 reserves title, artist and editor year/genre text (96+16 split in
        // AlbumEditor with 24dp card padding). This intentionally errs toward COMPACT.
        val minTracks = MIN_TRACKS_WIDTH + 180f * extraScale
        val minPlayer = MIN_PLAYER_WIDTH + 160f * extraScale
        // Extra line-height/wrapping reserve: 96dp wide; book additionally reserves 96dp
        // across its stacked title/artist/elapsed blocks and resident card approach.
        val minWideHeight = WIDE_PLAYER_CHROME + MIN_WIDE_COVER + 96f * extraScale
        if (contentWidthDp < minTracks + minPlayer || contentHeightDp < minWideHeight) {
            return Layout(Mode.COMPACT, PaneBounds(0f, 0f, contentWidthDp, contentHeightDp))
        }

        val split = (contentWidthDp * PREFERRED_TRACKS_FRACTION)
            .coerceIn(minTracks, contentWidthDp - minPlayer)
        val tracks = PaneBounds(0f, 0f, split, contentHeightDp)
        val player = PaneBounds(split, 0f, contentWidthDp, contentHeightDp)
        // Native phone sleeve formula; unlike a ratio breakpoint, a wider player requires
        // MORE vertical space for BOOK. WIDE's cover is height-limited by its future renderer.
        val bookCover = (player.width - 32f) * 2f / 3f
        val editorTop = bookCover + BOOK_PLAYER_CHROME + 192f * extraScale + EDITOR_GAP
        val minEditor = MIN_EDITOR_PREVIEW + 64f * extraScale
        return if (contentHeightDp >= editorTop + minEditor) {
            Layout(Mode.BOOK, player, tracks,
                PaneBounds(split + INSET, editorTop, contentWidthDp - INSET, contentHeightDp))
        } else {
            Layout(Mode.WIDE, player, tracks)
        }
    }
}
