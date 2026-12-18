package dev.multisync.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Custom HyperOS Duotone navigation icons (Bottom Bar Scheme A) for both
 * NavigationBar (mobile) and NavigationRail (tablet/wide screens).
 */
internal object NavIcons {
    private val Ink = SolidColor(Color.Black)

    val SoftwareOutline: ImageVector by lazy {
        navVector("NavSoftwareOutline") {
            path(stroke = Ink, strokeLineWidth = 1.85f) {
                addRoundedRect(3.5f, 3.5f, 7f, 7f, 2.2f)
                addRoundedRect(3.5f, 13.5f, 7f, 7f, 2.2f)
                addRoundedRect(13.5f, 13.5f, 7f, 7f, 2.2f)
            }
            group(rotate = 10f, pivotX = 17f, pivotY = 7f) {
                path(stroke = Ink, strokeLineWidth = 1.85f) {
                    addRoundedRect(13.5f, 3.5f, 7f, 7f, 2.2f)
                }
            }
        }
    }

    val SoftwareSelected: ImageVector by lazy {
        navVector("NavSoftwareSelected") {
            path(fill = Ink, fillAlpha = 0.22f, stroke = Ink, strokeLineWidth = 1.9f) {
                addRoundedRect(3.5f, 3.5f, 7f, 7f, 2.2f)
                addRoundedRect(3.5f, 13.5f, 7f, 7f, 2.2f)
                addRoundedRect(13.5f, 13.5f, 7f, 7f, 2.2f)
            }
            group(rotate = 10f, pivotX = 17f, pivotY = 7f) {
                path(fill = Ink, stroke = Ink, strokeLineWidth = 1.2f) {
                    addRoundedRect(13.5f, 3.5f, 7f, 7f, 2.2f)
                }
            }
        }
    }

    val BackupOutline: ImageVector by lazy {
        navVector("NavBackupOutline") {
            path(stroke = Ink, strokeLineWidth = 1.85f, strokeLineJoin = StrokeJoin.Round) {
                addFolderContour()
            }
            path(stroke = Ink, strokeLineWidth = 1.85f, strokeLineCap = StrokeCap.Round) {
                moveTo(8.5f, 13.5f)
                horizontalLineTo(15.5f)
            }
        }
    }

    val BackupSelected: ImageVector by lazy {
        navVector("NavBackupSelected") {
            path(fill = Ink, fillAlpha = 0.20f, stroke = Ink, strokeLineWidth = 1.9f, strokeLineJoin = StrokeJoin.Round) {
                addFolderContour()
            }
            path(stroke = Ink, strokeLineWidth = 2.1f, strokeLineCap = StrokeCap.Round) {
                moveTo(8.5f, 13.5f)
                horizontalLineTo(15.5f)
                moveTo(12.0f, 10.8f)
                verticalLineTo(16.2f)
            }
        }
    }

    val TransfersOutline: ImageVector by lazy {
        navVector("NavTransfersOutline") {
            path(
                stroke = Ink,
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8.2f, 18.5f)
                verticalLineTo(6.2f)
                moveTo(4.8f, 9.6f)
                lineTo(8.2f, 6.2f)
                lineTo(11.6f, 9.6f)
                moveTo(15.8f, 5.5f)
                verticalLineTo(17.8f)
                moveTo(12.4f, 14.4f)
                lineTo(15.8f, 17.8f)
                lineTo(19.2f, 14.4f)
            }
        }
    }

    val TransfersSelected: ImageVector by lazy {
        navVector("NavTransfersSelected") {
            path(fill = Ink, fillAlpha = 0.16f) {
                addRoundedRect(3f, 3f, 18f, 18f, 6f)
            }
            path(
                stroke = Ink,
                strokeLineWidth = 2.1f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8.5f, 17.8f)
                verticalLineTo(6.8f)
                moveTo(5.4f, 9.9f)
                lineTo(8.5f, 6.8f)
                lineTo(11.6f, 9.9f)
                moveTo(15.5f, 6.2f)
                verticalLineTo(17.2f)
                moveTo(12.4f, 14.1f)
                lineTo(15.5f, 17.2f)
                lineTo(18.6f, 14.1f)
            }
        }
    }

    val SettingsOutline: ImageVector by lazy {
        navVector("NavSettingsOutline") {
            path(stroke = Ink, strokeLineWidth = 1.85f, strokeLineCap = StrokeCap.Round) {
                // Top track split around the knob circle (center 9.2, radius 2.6)
                moveTo(4.5f, 7.5f)
                horizontalLineTo(6.6f)
                moveTo(11.8f, 7.5f)
                horizontalLineTo(19.5f)
                // Bottom track split around the knob circle (center 14.8, radius 2.6)
                moveTo(4.5f, 16.5f)
                horizontalLineTo(12.2f)
                moveTo(17.4f, 16.5f)
                horizontalLineTo(19.5f)
            }
            path(stroke = Ink, strokeLineWidth = 1.85f) {
                addCircle(9.2f, 7.5f, 2.6f)
                addCircle(14.8f, 16.5f, 2.6f)
            }
        }
    }

    val SettingsSelected: ImageVector by lazy {
        navVector("NavSettingsSelected") {
            path(stroke = Ink, strokeAlpha = 0.45f, strokeLineWidth = 2.0f, strokeLineCap = StrokeCap.Round) {
                moveTo(4.5f, 7.5f)
                horizontalLineTo(19.5f)
                moveTo(4.5f, 16.5f)
                horizontalLineTo(19.5f)
            }
            path(fill = Ink, fillAlpha = 0.18f) {
                addCircle(9.2f, 7.5f, 4.1f)
                addCircle(14.8f, 16.5f, 4.1f)
            }
            path(fill = Ink) {
                addCircle(9.2f, 7.5f, 3.0f)
                addCircle(14.8f, 16.5f, 3.0f)
            }
        }
    }

    private inline fun navVector(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply(block).build()

    private fun PathBuilder.addFolderContour() {
        moveTo(3.5f, 7.2f)
        curveTo(3.5f, 5.7f, 4.7f, 4.5f, 6.2f, 4.5f)
        horizontalLineTo(9.6f)
        curveTo(10.3f, 4.5f, 11.0f, 4.8f, 11.4f, 5.4f)
        lineTo(12.6f, 7.0f)
        horizontalLineTo(17.8f)
        curveTo(19.3f, 7.0f, 20.5f, 8.2f, 20.5f, 9.7f)
        verticalLineTo(16.8f)
        curveTo(20.5f, 18.3f, 19.3f, 19.5f, 17.8f, 19.5f)
        horizontalLineTo(6.2f)
        curveTo(4.7f, 19.5f, 3.5f, 18.3f, 3.5f, 16.8f)
        close()
    }

    private fun PathBuilder.addRoundedRect(x: Float, y: Float, w: Float, h: Float, r: Float) {
        moveTo(x + r, y)
        horizontalLineTo(x + w - r)
        arcTo(r, r, 0f, false, true, x + w, y + r)
        verticalLineTo(y + h - r)
        arcTo(r, r, 0f, false, true, x + w - r, y + h)
        horizontalLineTo(x + r)
        arcTo(r, r, 0f, false, true, x, y + h - r)
        verticalLineTo(y + r)
        arcTo(r, r, 0f, false, true, x + r, y)
        close()
    }

    private fun PathBuilder.addCircle(cx: Float, cy: Float, r: Float) {
        moveTo(cx + r, cy)
        arcTo(r, r, 0f, false, true, cx - r, cy)
        arcTo(r, r, 0f, false, true, cx + r, cy)
        close()
    }
}
