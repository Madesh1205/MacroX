package com.example.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight 24x24 Material-style vector icons used across MacroX.
 * Keeps the APK small by avoiding the ~45 MB material-icons-extended library.
 */
object MacroXIcons {

    private fun icon(
        name: String,
        pathFillType: PathFillType = PathFillType.NonZero,
        block: PathBuilder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(
            fill = SolidColor(Color.Black),
            pathFillType = pathFillType,
            pathBuilder = block
        )
    }.build()

    val Stop: ImageVector by lazy {
        icon("Stop") {
            moveTo(6f, 6f)
            horizontalLineTo(18f)
            verticalLineTo(18f)
            horizontalLineTo(6f)
            close()
        }
    }

    val Pause: ImageVector by lazy {
        icon("Pause") {
            moveTo(6f, 19f)
            horizontalLineTo(10f)
            verticalLineTo(5f)
            horizontalLineTo(6f)
            close()
            moveTo(14f, 5f)
            verticalLineTo(19f)
            horizontalLineTo(18f)
            verticalLineTo(5f)
            close()
        }
    }

    val Save: ImageVector by lazy {
        icon("Save") {
            moveTo(17f, 3f)
            horizontalLineTo(5f)
            curveTo(3.89f, 3f, 3f, 3.9f, 3f, 5f)
            verticalLineTo(19f)
            curveTo(3f, 20.1f, 3.89f, 21f, 5f, 21f)
            horizontalLineTo(19f)
            curveTo(20.1f, 21f, 21f, 20.1f, 21f, 19f)
            verticalLineTo(7f)
            lineTo(17f, 3f)
            close()
            moveTo(12f, 19f)
            curveTo(10.34f, 19f, 9f, 17.66f, 9f, 16f)
            reflectiveCurveTo(10.34f, 13f, 12f, 13f)
            reflectiveCurveTo(15f, 14.34f, 15f, 16f)
            reflectiveCurveTo(13.66f, 19f, 12f, 19f)
            close()
            moveTo(15f, 9f)
            horizontalLineTo(5f)
            verticalLineTo(5f)
            horizontalLineTo(15f)
            verticalLineTo(9f)
            close()
        }
    }

    val FiberManualRecordFilled: ImageVector by lazy {
        icon("FiberManualRecordFilled") {
            moveTo(12f, 4f)
            arcTo(8f, 8f, 0f, true, true, 11.99f, 4f)
            close()
        }
    }

    val FiberManualRecordOutlined: ImageVector by lazy {
        icon("FiberManualRecordOutlined", PathFillType.EvenOdd) {
            moveTo(12f, 4f)
            arcTo(8f, 8f, 0f, true, true, 11.99f, 4f)
            close()
            moveTo(12f, 6.2f)
            arcTo(5.8f, 5.8f, 0f, true, false, 12.01f, 6.2f)
            close()
        }
    }

    val FolderOpenFilled: ImageVector by lazy {
        icon("FolderOpenFilled") {
            moveTo(20f, 6f)
            horizontalLineTo(12f)
            lineTo(10f, 4f)
            horizontalLineTo(4f)
            curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f)
            verticalLineTo(18f)
            curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
            horizontalLineTo(20f)
            curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
            verticalLineTo(8f)
            curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
            close()
            moveTo(20f, 18f)
            horizontalLineTo(4f)
            verticalLineTo(8f)
            horizontalLineTo(20f)
            verticalLineTo(18f)
            close()
        }
    }

    val FolderOpenOutlined: ImageVector by lazy {
        icon("FolderOpenOutlined") {
            moveTo(20f, 6f)
            horizontalLineTo(12f)
            lineTo(10f, 4f)
            horizontalLineTo(4f)
            curveTo(2.9f, 4f, 2.01f, 4.9f, 2.01f, 6f)
            lineTo(2f, 18f)
            curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
            horizontalLineTo(20f)
            curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
            verticalLineTo(8f)
            curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
            close()
            moveTo(20f, 18f)
            horizontalLineTo(4f)
            verticalLineTo(8f)
            horizontalLineTo(20f)
            verticalLineTo(18f)
            close()
        }
    }

    val LayersFilled: ImageVector by lazy {
        icon("LayersFilled") {
            moveTo(11.99f, 18.54f)
            lineTo(4.62f, 12.81f)
            lineTo(3f, 14.07f)
            lineTo(12f, 21.07f)
            lineTo(21f, 14.07f)
            lineTo(19.37f, 12.8f)
            lineTo(11.99f, 18.54f)
            close()
            moveTo(12f, 16f)
            lineTo(19.36f, 10.27f)
            lineTo(21f, 9f)
            lineTo(12f, 2f)
            lineTo(3f, 9f)
            lineTo(4.63f, 10.27f)
            lineTo(12f, 16f)
            close()
        }
    }

    val LayersOutlined: ImageVector by lazy {
        icon("LayersOutlined") {
            moveTo(11.99f, 18.54f)
            lineTo(4.62f, 12.81f)
            lineTo(3f, 14.07f)
            lineTo(12f, 21.07f)
            lineTo(21f, 14.07f)
            lineTo(19.37f, 12.8f)
            lineTo(11.99f, 18.54f)
            close()
            moveTo(12f, 16f)
            lineTo(19.36f, 10.27f)
            lineTo(21f, 9f)
            lineTo(12f, 2f)
            lineTo(3f, 9f)
            lineTo(4.63f, 10.27f)
            lineTo(12f, 16f)
            close()
            moveTo(12f, 4.53f)
            lineTo(17.74f, 9f)
            lineTo(12f, 13.47f)
            lineTo(6.26f, 9f)
            lineTo(12f, 4.53f)
            close()
        }
    }

    val Memory: ImageVector by lazy {
        icon("Memory") {
            moveTo(15f, 9f)
            horizontalLineTo(9f)
            verticalLineTo(15f)
            horizontalLineTo(15f)
            verticalLineTo(9f)
            close()
            moveTo(13f, 13f)
            horizontalLineTo(11f)
            verticalLineTo(11f)
            horizontalLineTo(13f)
            verticalLineTo(13f)
            close()
            moveTo(21f, 11f)
            verticalLineTo(9f)
            horizontalLineTo(19f)
            verticalLineTo(7f)
            curveTo(19f, 5.9f, 18.1f, 5f, 17f, 5f)
            horizontalLineTo(15f)
            verticalLineTo(3f)
            horizontalLineTo(13f)
            verticalLineTo(5f)
            horizontalLineTo(11f)
            verticalLineTo(3f)
            horizontalLineTo(9f)
            verticalLineTo(5f)
            horizontalLineTo(7f)
            curveTo(5.9f, 5f, 5f, 5.9f, 5f, 7f)
            verticalLineTo(9f)
            horizontalLineTo(3f)
            verticalLineTo(11f)
            horizontalLineTo(5f)
            verticalLineTo(13f)
            horizontalLineTo(3f)
            verticalLineTo(15f)
            horizontalLineTo(5f)
            verticalLineTo(17f)
            curveTo(5f, 18.1f, 5.9f, 19f, 7f, 19f)
            horizontalLineTo(9f)
            verticalLineTo(21f)
            horizontalLineTo(11f)
            verticalLineTo(19f)
            horizontalLineTo(13f)
            verticalLineTo(21f)
            horizontalLineTo(15f)
            verticalLineTo(19f)
            horizontalLineTo(17f)
            curveTo(18.1f, 19f, 19f, 18.1f, 19f, 17f)
            verticalLineTo(15f)
            horizontalLineTo(21f)
            verticalLineTo(13f)
            horizontalLineTo(19f)
            verticalLineTo(11f)
            horizontalLineTo(21f)
            close()
            moveTo(17f, 17f)
            horizontalLineTo(7f)
            verticalLineTo(7f)
            horizontalLineTo(17f)
            verticalLineTo(17f)
            close()
        }
    }

    val TouchApp: ImageVector by lazy {
        icon("TouchApp") {
            moveTo(9f, 11.24f)
            verticalLineTo(7.5f)
            curveTo(9f, 6.12f, 10.12f, 5f, 11.5f, 5f)
            reflectiveCurveTo(14f, 6.12f, 14f, 7.5f)
            verticalLineTo(11.24f)
            curveTo(15.21f, 10.43f, 16f, 9.06f, 16f, 7.5f)
            curveTo(16f, 5.01f, 13.99f, 3f, 11.5f, 3f)
            reflectiveCurveTo(7f, 5.01f, 7f, 7.5f)
            curveTo(7f, 9.06f, 7.79f, 10.43f, 9f, 11.24f)
            close()
            moveTo(18.84f, 15.87f)
            lineTo(14.3f, 13.61f)
            curveTo(14.08f, 13.5f, 13.84f, 13.44f, 13.59f, 13.44f)
            horizontalLineTo(13f)
            verticalLineTo(7.5f)
            curveTo(13f, 6.67f, 12.33f, 6f, 11.5f, 6f)
            reflectiveCurveTo(10f, 6.67f, 10f, 7.5f)
            verticalLineTo(16.74f)
            lineTo(6.97f, 16.11f)
            curveTo(6.35f, 15.98f, 5.71f, 16.21f, 5.33f, 16.72f)
            lineTo(4.71f, 17.55f)
            lineTo(9.65f, 22.49f)
            curveTo(9.98f, 22.82f, 10.43f, 23f, 10.9f, 23f)
            horizontalLineTo(17.5f)
            curveTo(18.43f, 23f, 19.2f, 22.32f, 19.34f, 21.4f)
            lineTo(19.99f, 17.16f)
            curveTo(20.11f, 16.57f, 19.56f, 16.23f, 18.84f, 15.87f)
            close()
        }
    }

    val PanTool: ImageVector by lazy {
        icon("PanTool") {
            moveTo(12f, 2f)
            curveTo(11.17f, 2f, 10.5f, 2.67f, 10.5f, 3.5f)
            verticalLineTo(11f)
            horizontalLineTo(9.5f)
            verticalLineTo(5f)
            curveTo(9.5f, 4.17f, 8.83f, 3.5f, 8f, 3.5f)
            reflectiveCurveTo(6.5f, 4.17f, 6.5f, 5f)
            verticalLineTo(13.5f)
            lineTo(4.7f, 12.3f)
            curveTo(4.06f, 11.88f, 3.21f, 12.06f, 2.8f, 12.71f)
            curveTo(2.43f, 13.28f, 2.55f, 14.04f, 3.06f, 14.47f)
            lineTo(8.5f, 20.4f)
            curveTo(9.26f, 21.41f, 10.44f, 22f, 11.7f, 22f)
            horizontalLineTo(16f)
            curveTo(18.76f, 22f, 21f, 19.76f, 21f, 17f)
            verticalLineTo(8.5f)
            curveTo(21f, 7.67f, 20.33f, 7f, 19.5f, 7f)
            reflectiveCurveTo(18f, 7.67f, 18f, 8.5f)
            verticalLineTo(11.5f)
            horizontalLineTo(17f)
            verticalLineTo(5.5f)
            curveTo(17f, 4.67f, 16.33f, 4f, 15.5f, 4f)
            reflectiveCurveTo(14f, 4.67f, 14f, 5.5f)
            verticalLineTo(11f)
            horizontalLineTo(13.5f)
            verticalLineTo(3.5f)
            curveTo(13.5f, 2.67f, 12.83f, 2f, 12f, 2f)
            close()
        }
    }

    val SwipeRight: ImageVector by lazy {
        icon("SwipeRight") {
            moveTo(20f, 12f)
            lineTo(15f, 7f)
            verticalLineTo(10.5f)
            horizontalLineTo(9.83f)
            curveTo(9.42f, 9.06f, 8.08f, 8f, 6.5f, 8f)
            curveTo(4.57f, 8f, 3f, 9.57f, 3f, 11.5f)
            reflectiveCurveTo(4.57f, 15f, 6.5f, 15f)
            curveTo(8.08f, 15f, 9.42f, 13.94f, 9.83f, 12.5f)
            horizontalLineTo(15f)
            verticalLineTo(16f)
            lineTo(20f, 12f)
            close()
        }
    }

    val ContentCopy: ImageVector by lazy {
        icon("ContentCopy") {
            moveTo(16f, 1f)
            horizontalLineTo(4f)
            curveTo(2.9f, 1f, 2f, 1.9f, 2f, 3f)
            verticalLineTo(17f)
            horizontalLineTo(4f)
            verticalLineTo(3f)
            horizontalLineTo(16f)
            verticalLineTo(1f)
            close()
            moveTo(19f, 5f)
            horizontalLineTo(8f)
            curveTo(6.9f, 5f, 6f, 5.9f, 6f, 7f)
            verticalLineTo(21f)
            curveTo(6f, 22.1f, 6.9f, 23f, 8f, 23f)
            horizontalLineTo(19f)
            curveTo(20.1f, 23f, 21f, 22.1f, 21f, 21f)
            verticalLineTo(7f)
            curveTo(21f, 5.9f, 20.1f, 5f, 19f, 5f)
            close()
            moveTo(19f, 21f)
            horizontalLineTo(8f)
            verticalLineTo(7f)
            horizontalLineTo(19f)
            verticalLineTo(21f)
            close()
        }
    }

    val RenameOutline: ImageVector by lazy {
        icon("RenameOutline") {
            moveTo(18.42f, 9.22f)
            lineTo(9.83f, 17.81f)
            horizontalLineTo(6f)
            verticalLineTo(13.98f)
            lineTo(14.59f, 5.39f)
            lineTo(18.42f, 9.22f)
            close()
            moveTo(19.83f, 7.81f)
            lineTo(16f, 3.98f)
            lineTo(17.41f, 2.56f)
            curveTo(17.8f, 2.17f, 18.44f, 2.17f, 18.83f, 2.56f)
            lineTo(21.25f, 4.98f)
            curveTo(21.64f, 5.37f, 21.64f, 6.01f, 21.25f, 6.4f)
            lineTo(19.83f, 7.81f)
            close()
            moveTo(4f, 20f)
            horizontalLineTo(20f)
            verticalLineTo(22f)
            horizontalLineTo(4f)
            verticalLineTo(20f)
            close()
        }
    }

    val ErrorOutline: ImageVector by lazy {
        icon("ErrorOutline") {
            moveTo(11f, 15f)
            horizontalLineTo(13f)
            verticalLineTo(17f)
            horizontalLineTo(11f)
            verticalLineTo(15f)
            close()
            moveTo(11f, 7f)
            horizontalLineTo(13f)
            verticalLineTo(13f)
            horizontalLineTo(11f)
            verticalLineTo(7f)
            close()
            moveTo(11.99f, 2f)
            curveTo(6.47f, 2f, 2f, 6.48f, 2f, 12f)
            reflectiveCurveTo(6.47f, 22f, 11.99f, 22f)
            curveTo(17.52f, 22f, 22f, 17.52f, 22f, 12f)
            reflectiveCurveTo(17.52f, 2f, 11.99f, 2f)
            close()
            moveTo(12f, 20f)
            curveTo(7.58f, 20f, 4f, 16.42f, 4f, 12f)
            reflectiveCurveTo(7.58f, 4f, 12f, 4f)
            reflectiveCurveTo(20f, 7.58f, 20f, 12f)
            reflectiveCurveTo(16.42f, 20f, 12f, 20f)
            close()
        }
    }

    val WarningAmber: ImageVector by lazy {
        icon("WarningAmber") {
            moveTo(12f, 5.99f)
            lineTo(19.53f, 19f)
            horizontalLineTo(4.47f)
            lineTo(12f, 5.99f)
            close()
            moveTo(12f, 2f)
            lineTo(1f, 21f)
            horizontalLineTo(23f)
            lineTo(12f, 2f)
            close()
            moveTo(13f, 16f)
            horizontalLineTo(11f)
            verticalLineTo(18f)
            horizontalLineTo(13f)
            verticalLineTo(16f)
            close()
            moveTo(13f, 10f)
            horizontalLineTo(11f)
            verticalLineTo(14f)
            horizontalLineTo(13f)
            verticalLineTo(10f)
            close()
        }
    }

    val FileDownload: ImageVector by lazy {
        icon("FileDownload") {
            moveTo(19f, 9f)
            horizontalLineTo(15f)
            verticalLineTo(3f)
            horizontalLineTo(9f)
            verticalLineTo(9f)
            horizontalLineTo(5f)
            lineTo(12f, 16f)
            lineTo(19f, 9f)
            close()
            moveTo(5f, 18f)
            verticalLineTo(20f)
            horizontalLineTo(19f)
            verticalLineTo(18f)
            horizontalLineTo(5f)
            close()
        }
    }

    val FileUpload: ImageVector by lazy {
        icon("FileUpload") {
            moveTo(9f, 16f)
            horizontalLineTo(15f)
            verticalLineTo(10f)
            horizontalLineTo(19f)
            lineTo(12f, 3f)
            lineTo(5f, 10f)
            horizontalLineTo(9f)
            verticalLineTo(16f)
            close()
            moveTo(5f, 18f)
            verticalLineTo(20f)
            horizontalLineTo(19f)
            verticalLineTo(18f)
            horizontalLineTo(5f)
            close()
        }
    }

    val RestartAlt: ImageVector by lazy {
        icon("RestartAlt") {
            moveTo(12f, 5f)
            verticalLineTo(1f)
            lineTo(7f, 6f)
            lineTo(12f, 11f)
            verticalLineTo(7f)
            curveTo(15.31f, 7f, 18f, 9.69f, 18f, 13f)
            reflectiveCurveTo(15.31f, 19f, 12f, 19f)
            reflectiveCurveTo(6f, 16.31f, 6f, 13f)
            horizontalLineTo(4f)
            curveTo(4f, 17.42f, 7.58f, 21f, 12f, 21f)
            reflectiveCurveTo(20f, 17.42f, 20f, 13f)
            reflectiveCurveTo(16.42f, 5f, 12f, 5f)
            close()
        }
    }

    val Sort: ImageVector by lazy {
        icon("Sort") {
            moveTo(3f, 18f)
            horizontalLineTo(9f)
            verticalLineTo(16f)
            horizontalLineTo(3f)
            verticalLineTo(18f)
            close()
            moveTo(3f, 6f)
            verticalLineTo(8f)
            horizontalLineTo(21f)
            verticalLineTo(6f)
            horizontalLineTo(3f)
            close()
            moveTo(3f, 13f)
            horizontalLineTo(15f)
            verticalLineTo(11f)
            horizontalLineTo(3f)
            verticalLineTo(13f)
            close()
        }
    }

    val HelpOutline: ImageVector by lazy {
        icon("HelpOutline") {
            moveTo(11f, 18f)
            horizontalLineTo(13f)
            verticalLineTo(16f)
            horizontalLineTo(11f)
            verticalLineTo(18f)
            close()
            moveTo(12f, 2f)
            curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
            reflectiveCurveTo(6.48f, 22f, 12f, 22f)
            reflectiveCurveTo(22f, 17.52f, 22f, 12f)
            reflectiveCurveTo(17.52f, 2f, 12f, 2f)
            close()
            moveTo(12f, 20f)
            curveTo(7.59f, 20f, 4f, 16.41f, 4f, 12f)
            reflectiveCurveTo(7.59f, 4f, 12f, 4f)
            reflectiveCurveTo(20f, 7.59f, 20f, 12f)
            reflectiveCurveTo(16.41f, 20f, 12f, 20f)
            close()
            moveTo(12f, 6f)
            curveTo(9.79f, 6f, 8f, 7.79f, 8f, 10f)
            horizontalLineTo(10f)
            curveTo(10f, 8.9f, 10.9f, 8f, 12f, 8f)
            reflectiveCurveTo(14f, 8.9f, 14f, 10f)
            curveTo(14f, 12f, 11f, 11.75f, 11f, 15f)
            horizontalLineTo(13f)
            curveTo(13f, 12.75f, 16f, 12.5f, 16f, 10f)
            curveTo(16f, 7.79f, 14.21f, 6f, 12f, 6f)
            close()
        }
    }

    val ExpandMore: ImageVector by lazy {
        icon("ExpandMore") {
            moveTo(16.59f, 8.59f)
            lineTo(12f, 13.17f)
            lineTo(7.41f, 8.59f)
            lineTo(6f, 10f)
            lineTo(12f, 16f)
            lineTo(18f, 10f)
            close()
        }
    }

    val ExpandLess: ImageVector by lazy {
        icon("ExpandLess") {
            moveTo(12f, 8f)
            lineTo(6f, 14f)
            lineTo(7.41f, 15.41f)
            lineTo(12f, 10.83f)
            lineTo(16.59f, 15.41f)
            lineTo(18f, 14f)
            close()
        }
    }

    val MenuBook: ImageVector by lazy {
        icon("MenuBook") {
            moveTo(21f, 5f)
            curveTo(19.89f, 4.65f, 18.67f, 4.5f, 17.5f, 4.5f)
            curveTo(15.55f, 4.5f, 13.45f, 4.9f, 12f, 6f)
            curveTo(10.55f, 4.9f, 8.45f, 4.5f, 6.5f, 4.5f)
            curveTo(4.55f, 4.5f, 2.45f, 4.9f, 1f, 6f)
            verticalLineTo(20.65f)
            curveTo(1f, 20.9f, 1.25f, 21.15f, 1.5f, 21.15f)
            curveTo(1.6f, 21.15f, 1.65f, 21.1f, 1.75f, 21.1f)
            curveTo(3.1f, 20.45f, 5.05f, 20f, 6.5f, 20f)
            curveTo(8.45f, 20f, 10.55f, 20.4f, 12f, 21.5f)
            curveTo(13.35f, 20.65f, 15.8f, 20f, 17.5f, 20f)
            curveTo(19.15f, 20f, 20.85f, 20.3f, 22.25f, 21.05f)
            curveTo(22.35f, 21.1f, 22.4f, 21.1f, 22.5f, 21.1f)
            curveTo(22.75f, 21.1f, 23f, 20.85f, 23f, 20.6f)
            verticalLineTo(6f)
            curveTo(22.4f, 5.55f, 21.75f, 5.25f, 21f, 5f)
            close()
            moveTo(21f, 18.5f)
            curveTo(19.9f, 18.15f, 18.7f, 18f, 17.5f, 18f)
            curveTo(15.8f, 18f, 13.35f, 18.65f, 12f, 19.5f)
            verticalLineTo(8f)
            curveTo(13.35f, 7.15f, 15.8f, 6.5f, 17.5f, 6.5f)
            curveTo(18.7f, 6.5f, 19.9f, 6.65f, 21f, 7f)
            verticalLineTo(18.5f)
            close()
        }
    }
}
