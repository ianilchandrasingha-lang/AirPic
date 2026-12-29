package app.framed.camera.ui.library

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.framed.camera.FramedViewModel
import app.framed.camera.data.PhotoProject
import app.framed.camera.ui.theme.FramedColors
import app.framed.camera.ui.theme.Glass
import app.framed.camera.ui.theme.liquidGlass
import coil.compose.AsyncImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun dayLabel(epochMs: Long): String {
    val day = Calendar.getInstance().apply { timeInMillis = epochMs }
    val now = Calendar.getInstance()
    fun same(a: Calendar, b: Calendar) =
        a[Calendar.YEAR] == b[Calendar.YEAR] && a[Calendar.DAY_OF_YEAR] == b[Calendar.DAY_OF_YEAR]
    if (same(day, now)) return "Today"
    now.add(Calendar.DAY_OF_YEAR, -1)
    if (same(day, now)) return "Yesterday"
    return SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date(epochMs))
}

private fun imageFile(project: PhotoProject): File =
    File(project.thumbnailPath).takeIf { it.exists() } ?: File(project.originalPath)

@Composable
fun LibraryScreen(
    viewModel: FramedViewModel,
    onBackToCamera: () -> Unit,
    onImportPhoto: () -> Unit,
) {
    val state = viewModel.library
    val projects by viewModel.projects.collectAsState()
    var deleteIds by remember { mutableStateOf<Set<String>?>(null) }
    val context = LocalContext.current
    val view = LocalView.current

    val filtered = remember(projects, state.filter, state.favourites) {
        projects.filter {
            when (state.filter) {
                LibraryFilter.ALL -> true
                LibraryFilter.FAVOURITES -> it.id in state.favourites
                LibraryFilter.IMPORTED -> it.isImported
                LibraryFilter.RAW -> it.rawDngPath != null
            }
        }.sortedByDescending { it.createdAtEpochMs }
    }
    // Bursts show as one stack (their newest shot) until opened.
    val bursts = remember(filtered) { filtered.filter { it.exif.burstId != null }.groupBy { it.exif.burstId!! } }
    val open = state.openBurst?.takeIf { it in bursts }
    val shown = remember(filtered, open) {
        if (open != null) bursts.getValue(open)
        else filtered.distinctBy { it.exif.burstId ?: it.id }
    }
    /** Selecting a stack selects every shot in it. */
    fun idsOf(photo: PhotoProject): Set<String> =
        if (open == null) bursts[photo.exif.burstId]?.map { it.id }?.toSet() ?: setOf(photo.id)
        else setOf(photo.id)
    fun toggle(photo: PhotoProject) {
        val ids = idsOf(photo)
        state.selected = if (state.selected.containsAll(ids)) state.selected - ids else state.selected + ids
    }
    val selection = filtered.filter { it.id in state.selected }
    val selecting = state.selected.isNotEmpty()
    val burstGrid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()

    fun closeBurst() {
        state.openBurst = null
        state.selected = emptySet()
    }
    BackHandler(enabled = state.viewerId != null || selecting || open != null) {
        when {
            state.viewerId != null -> state.viewerId = null
            selecting -> state.selected = emptySet()
            else -> closeBurst()
        }
    }
    LaunchedEffect(state.shareIntent) {
        state.shareIntent?.let {
            state.shareIntent = null
            context.startActivity(it)
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
            state.message = null
        }
    }
    DisposableEffect(state.progress != null) {
        view.keepScreenOn = state.progress != null
        onDispose { view.keepScreenOn = false }
    }

    Box(Modifier.fillMaxSize().background(Glass.Backdrop)) {
        val viewerIndex = shown.indexOfFirst { it.id == state.viewerId }
        if (viewerIndex >= 0) {
            PhotoViewer(state, shown, viewerIndex, { viewModel.openEditor(it) }) { deleteIds = setOf(it) }
        } else {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (selecting) {
                        RoundButton(Icons.Rounded.Close, "Cancel selection") { state.selected = emptySet() }
                    } else if (open != null) {
                        RoundButton(Icons.AutoMirrored.Rounded.ArrowBack, "Library") { closeBurst() }
                    } else {
                        RoundButton(Icons.AutoMirrored.Rounded.ArrowBack, "Camera", onClick = onBackToCamera)
                    }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(
                            if (selecting) "${selection.size} selected" else if (open != null) "Burst" else "Library",
                            color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        )
                        Text(
                            (if (open != null) shown.size else filtered.size).let { if (it == 1) "1 photo" else "$it photos" },
                            color = FramedColors.WarmGray, fontSize = 12.sp,
                        )
                    }
                    if (selecting) {
                        RoundButton(Icons.Rounded.SelectAll, "Select all") {
                            state.selected = (if (open != null) shown else filtered).map { it.id }.toSet()
                        }
                    } else {
                        RoundButton(Icons.Rounded.GridView, "Change grid size") { state.toggleColumns() }
                        RoundButton(Icons.Rounded.AddPhotoAlternate, "Import", onClick = onImportPhoto)
                    }
                }

                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LibraryFilter.entries.forEach { filter ->
                        val active = state.filter == filter
                        Text(
                            filter.label,
                            color = if (active) Color.Black else Color.White,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .liquidGlass(CircleShape, tint = if (active) FramedColors.TungstenAmber else null)
                                .clickable {
                                    state.filter = filter
                                    state.openBurst = null
                                    state.selected = emptySet()
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                if (shown.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            if (state.filter == LibraryFilter.ALL) "No photos yet" else "Nothing here yet",
                            color = FramedColors.WarmGray, fontSize = 15.sp,
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(state.columns),
                        state = if (open != null) burstGrid else state.grid,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) {
                        shown.groupBy { dayLabel(it.createdAtEpochMs) }.forEach { (day, photos) ->
                            item(key = "day-$day", span = { GridItemSpan(maxLineSpan) }) {
                                Text(
                                    day, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(start = 14.dp, top = 14.dp, bottom = 8.dp),
                                )
                            }
                            items(photos, key = { it.id }) { photo ->
                                Thumbnail(
                                    photo,
                                    favourite = photo.id in state.favourites,
                                    selecting = selecting,
                                    selected = state.selected.containsAll(idsOf(photo)),
                                    stackCount = idsOf(photo).size,
                                    onClick = {
                                        when {
                                            selecting -> toggle(photo)
                                            idsOf(photo).size > 1 -> state.openBurst = photo.exif.burstId
                                            else -> state.viewerId = photo.id
                                        }
                                    },
                                    onLongClick = { toggle(photo) },
                                )
                            }
                        }
                    }
                }

                if (selecting) {
                    val allFavourite = selection.all { it.id in state.favourites }
                    ActionBar {
                        Action(Icons.Rounded.IosShare, "Share") { state.share(selection) }
                        Action(Icons.Rounded.Download, "Save") { state.saveToGallery(selection) }
                        Action(
                            if (allFavourite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            "Favourite",
                        ) { state.setFavourite(selection.map { it.id }.toSet(), !allFavourite) }
                        Action(Icons.Rounded.DeleteOutline, "Delete", FramedColors.FilmCrimson) {
                            deleteIds = selection.map { it.id }.toSet()
                        }
                    }
                }
            }
        }

        state.progress?.let { label ->
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .liquidGlass(CircleShape, tint = Color(0xCC101014))
                    .clickable { state.cancel() }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text("$label · Tap to cancel", color = Color.White, fontSize = 13.sp)
            }
        }
    }

    deleteIds?.let { ids ->
        AlertDialog(
            onDismissRequest = { deleteIds = null },
            containerColor = FramedColors.ElevatedSurface,
            titleContentColor = FramedColors.Alabaster,
            textContentColor = FramedColors.WarmGray,
            shape = RoundedCornerShape(28.dp),
            title = { Text(if (ids.size == 1) "Delete photo?" else "Delete ${ids.size} photos?") },
            text = { Text("This can't be undone. Copies already saved to your gallery are kept.") },
            confirmButton = {
                TextButton(onClick = {
                    state.delete(ids)
                    deleteIds = null
                }) { Text("Delete", color = FramedColors.FilmCrimson, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { deleteIds = null }) { Text("Cancel", color = Color.White) }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Thumbnail(
    photo: PhotoProject,
    favourite: Boolean,
    selecting: Boolean,
    selected: Boolean,
    stackCount: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Box(
        Modifier.aspectRatio(1f).background(Color(0xFF1C1C1E))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        AsyncImage(
            model = imageFile(photo),
            contentDescription = "Photo",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().alpha(if (selected) 0.55f else 1f),
        )
        if (stackCount > 1) {
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                    .clip(RoundedCornerShape(6.dp)).background(Color(0xB3000000))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.BurstMode, "Burst", tint = Color.White, modifier = Modifier.size(12.dp))
                Text(" $stackCount", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (favourite) {
            Icon(
                Icons.Rounded.Favorite, "Favourite", tint = Color.White,
                modifier = Modifier.align(Alignment.BottomStart).padding(6.dp).size(14.dp),
            )
        }
        if (photo.rawDngPath != null) {
            Text(
                "RAW", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                    .clip(RoundedCornerShape(4.dp)).background(Color(0x99000000)).padding(horizontal = 4.dp),
            )
        }
        if (selecting) {
            Icon(
                if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                if (selected) "Selected" else "Not selected",
                tint = if (selected) FramedColors.TungstenAmber else Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).size(22.dp),
            )
        }
    }
}

@Composable
private fun PhotoViewer(
    state: LibraryState,
    photos: List<PhotoProject>,
    startIndex: Int,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val pager = rememberPagerState(initialPage = startIndex) { photos.size }
    var zoomed by remember { mutableStateOf(false) }
    val photo = photos.getOrNull(pager.currentPage) ?: photos.last()

    LaunchedEffect(pager.settledPage) {
        zoomed = false
        photos.getOrNull(pager.settledPage)?.let { state.viewerId = it.id }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundButton(Icons.AutoMirrored.Rounded.ArrowBack, "Library") { state.viewerId = null }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(dayLabel(photo.createdAtEpochMs), color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(photo.createdAtEpochMs)) +
                        "  ·  ${pager.currentPage + 1} of ${photos.size}",
                    color = FramedColors.WarmGray, fontSize = 11.sp,
                )
            }
            Spacer(Modifier.size(42.dp))
        }

        HorizontalPager(
            state = pager,
            userScrollEnabled = !zoomed,
            key = { photos[it].id },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { page ->
            ZoomablePhoto(photos[page], active = page == pager.currentPage) { zoomed = it }
        }

        val favourite = photo.id in state.favourites
        ActionBar {
            Action(Icons.Rounded.IosShare, "Share") { state.share(listOf(photo)) }
            Action(Icons.Rounded.Download, "Save") { state.saveToGallery(listOf(photo)) }
            Action(
                if (favourite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                "Favourite",
                if (favourite) FramedColors.TungstenAmber else Color.White,
            ) { state.setFavourite(setOf(photo.id), !favourite) }
            Action(Icons.Rounded.Tune, "Edit") { onEdit(photo.id) }
            Action(Icons.Rounded.DeleteOutline, "Delete", FramedColors.FilmCrimson) { onDelete(photo.id) }
        }
    }
}

/** Pinch or double-tap to zoom. One-finger swipes are left to the pager until zoomed in. */
@Composable
private fun ZoomablePhoto(photo: PhotoProject, active: Boolean, onZoomChange: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var rendered by remember { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(photo.id, photo.recipe) {
        rendered = try {
            renderViewerImage(photo)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null // Keep showing the thumbnail.
        }
    }
    // Zooming in swaps to a much sharper render; it is dropped again on leaving the page.
    var sharp by remember { mutableStateOf<Bitmap?>(null) }
    val wantsDetail = active && scale > 1f
    LaunchedEffect(photo.id, photo.recipe, wantsDetail) {
        if (!wantsDetail) {
            if (!active) sharp = null
        } else if (sharp == null) {
            sharp = try {
                renderViewerImage(photo, 4096)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
        }
    }
    LaunchedEffect(active) {
        if (!active) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    fun apply(nextScale: Float, pan: Offset, width: Int, height: Int) {
        scale = nextScale.coerceIn(1f, 5f)
        val maxX = width * (scale - 1f) / 2f
        val maxY = height * (scale - 1f) / 2f
        offset = if (scale == 1f) Offset.Zero else Offset(
            (offset.x + pan.x).coerceIn(-maxX, maxX),
            (offset.y + pan.y).coerceIn(-maxY, maxY),
        )
        onZoomChange(scale > 1f)
    }

    val modifier = Modifier.fillMaxSize().graphicsLayer {
        scaleX = scale
        scaleY = scale
        translationX = offset.x
        translationY = offset.y
    }
    Box(
        Modifier.fillMaxSize().clipToBounds()
            .pointerInput(photo.id) {
                detectTapGestures(onDoubleTap = {
                    apply(if (scale > 1f) 1f else 2.5f, Offset.Zero, size.width, size.height)
                })
            }
            .pointerInput(photo.id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers > 1 || scale > 1f) {
                            apply(scale * event.calculateZoom(), event.calculatePan(), size.width, size.height)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        val bitmap = sharp ?: rendered
        if (bitmap != null) {
            Image(bitmap.asImageBitmap(), "Photo", modifier = modifier, contentScale = ContentScale.Fit)
        } else {
            AsyncImage(model = imageFile(photo), contentDescription = "Photo", modifier = modifier, contentScale = ContentScale.Fit)
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(42.dp).liquidGlass(CircleShape)
            .clickable(onClickLabel = description, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun ActionBar(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(10.dp).liquidGlass(RoundedCornerShape(30.dp)).padding(vertical = 8.dp),
        content = content,
    )
}

@Composable
private fun RowScope.Action(icon: ImageVector, label: String, tint: Color = Color.White, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).clickable(role = Role.Button, onClick = onClick).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
        Text(label, color = tint, fontSize = 11.sp)
    }
}
