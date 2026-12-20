package androidx.compose.material.icons.automirrored.filled

import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

val Icons.AutoMirrored.Filled.FactCheck: ImageVector
    get() {
        if (_factCheck != null) return _factCheck!!
        _factCheck =
            ImageVector.Builder(
                name = "AutoMirrored.Filled.FactCheck",
                defaultWidth = 24.0.dp,
                defaultHeight = 24.0.dp,
                viewportWidth = 24.0f,
                viewportHeight = 24.0f,
                autoMirror = true,
            ).apply {
                path(
                    fill = SolidColor(Color.Black),
                    stroke = null,
                    pathFillType = PathFillType.NonZero,
                ) {
                    moveTo(20.0f, 3.0f)
                    horizontalLineTo(4.0f)
                    curveTo(2.9f, 3.0f, 2.0f, 3.9f, 2.0f, 5.0f)
                    verticalLineToRelative(14.0f)
                    curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
                    horizontalLineToRelative(16.0f)
                    curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
                    verticalLineTo(5.0f)
                    curveTo(22.0f, 3.9f, 21.1f, 3.0f, 20.0f, 3.0f)
                    close()
                    moveTo(10.0f, 17.0f)
                    horizontalLineTo(5.0f)
                    verticalLineToRelative(-2.0f)
                    horizontalLineToRelative(5.0f)
                    verticalLineTo(17.0f)
                    close()
                    moveTo(10.0f, 13.0f)
                    horizontalLineTo(5.0f)
                    verticalLineToRelative(-2.0f)
                    horizontalLineToRelative(5.0f)
                    verticalLineTo(13.0f)
                    close()
                    moveTo(10.0f, 9.0f)
                    horizontalLineTo(5.0f)
                    verticalLineTo(7.0f)
                    horizontalLineToRelative(5.0f)
                    verticalLineTo(9.0f)
                    close()
                    moveTo(14.82f, 15.0f)
                    lineTo(12.0f, 12.16f)
                    lineToRelative(1.41f, -1.41f)
                    lineToRelative(1.41f, 1.42f)
                    lineTo(17.99f, 9.0f)
                    lineToRelative(1.42f, 1.42f)
                    lineTo(14.82f, 15.0f)
                    close()
                }
            }.build()
        return _factCheck!!
    }

private var _factCheck: ImageVector? = null

val Icons.AutoMirrored.Filled.OpenInNew: ImageVector
    get() {
        if (_openInNew != null) return _openInNew!!
        _openInNew =
            ImageVector.Builder(
                name = "AutoMirrored.Filled.OpenInNew",
                defaultWidth = 24.0.dp,
                defaultHeight = 24.0.dp,
                viewportWidth = 24.0f,
                viewportHeight = 24.0f,
                autoMirror = true,
            ).apply {
                path(
                    fill = SolidColor(Color.Black),
                    stroke = null,
                    pathFillType = PathFillType.NonZero,
                ) {
                    moveTo(19.0f, 19.0f)
                    horizontalLineTo(5.0f)
                    verticalLineTo(5.0f)
                    horizontalLineToRelative(7.0f)
                    verticalLineTo(3.0f)
                    horizontalLineTo(5.0f)
                    curveToRelative(-1.11f, 0.0f, -2.0f, 0.9f, -2.0f, 2.0f)
                    verticalLineToRelative(14.0f)
                    curveToRelative(0.0f, 1.1f, 0.89f, 2.0f, 2.0f, 2.0f)
                    horizontalLineToRelative(14.0f)
                    curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
                    verticalLineToRelative(-7.0f)
                    horizontalLineToRelative(-2.0f)
                    verticalLineToRelative(7.0f)
                    close()
                    moveTo(14.0f, 3.0f)
                    verticalLineToRelative(2.0f)
                    horizontalLineToRelative(3.59f)
                    lineToRelative(-9.83f, 9.83f)
                    lineToRelative(1.41f, 1.41f)
                    lineTo(19.0f, 6.41f)
                    verticalLineTo(10.0f)
                    horizontalLineToRelative(2.0f)
                    verticalLineTo(3.0f)
                    horizontalLineToRelative(-7.0f)
                    close()
                }
            }.build()
        return _openInNew!!
    }

private var _openInNew: ImageVector? = null
