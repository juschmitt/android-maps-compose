package com.google.maps.android.compose.clustering

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.platform.AbstractComposeView
import androidx.core.graphics.applyCanvas
import androidx.compose.ui.geometry.Offset
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.MarkerOptions
import com.google.maps.android.clustering.Cluster
import com.google.maps.android.clustering.ClusterItem
import com.google.maps.android.clustering.ClusterManager
import com.google.maps.android.clustering.view.ClusterRenderer
import com.google.maps.android.clustering.view.DefaultClusterRenderer
import com.google.maps.android.compose.ComposeUiViewRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.core.graphics.createBitmap

internal interface ClusterRendererItemState<T : ClusterItem> {
    val unclusteredItems: State<Set<T>>
}

/**
 * Implementation of [ClusterRenderer] that renders marker bitmaps from Compose UI content.
 * [clusterContentState] renders clusters, and [clusterItemContentState] renders non-clustered
 * items.
 */
internal class ComposeUiClusterRenderer<T : ClusterItem>(
    private val context: Context,
    private val scope: CoroutineScope,
    map: GoogleMap,
    clusterManager: ClusterManager<T>,
    private val viewRendererState: State<ComposeUiViewRenderer>,
    private val clusterContentState: State<@Composable ((Cluster<T>) -> Unit)?>,
    private val clusterItemContentState: State<@Composable ((T) -> Unit)?>,
    private val clusterContentAnchorState: State<Offset>,
    private val clusterItemContentAnchorState: State<Offset>,
    private val clusterContentZIndexState: State<Float>,
    private val clusterItemContentZIndexState: State<Float>,
) : DefaultClusterRenderer<T>(
    context,
    map,
    clusterManager
), ClusterRendererItemState<T> {

    override val unclusteredItems = mutableStateOf(emptySet<T>())

    private val fakeCanvas = Canvas()
    private val keysToViews = mutableMapOf<ViewKey<T>, ViewInfo<T>>()
    private val itemViewPool = ArrayDeque<ViewInfo<T>>()
    private val clusterViewPool = ArrayDeque<ViewInfo<T>>()
    private val fallbackDescriptor: BitmapDescriptor =
        createBitmap(20, 20)
            .let(BitmapDescriptorFactory::fromBitmap)
    private val dirtyQueue = ArrayDeque<ViewInfo<T>>()
    private var flushDirtyKeysJob: Job? = null

    override fun onClustersChanged(clusters: Set<Cluster<T>>) {
        super.onClustersChanged(clusters)
        unclusteredItems.value = clusters.filter { !shouldRenderAsCluster(it) }
            .flatMap { it.items }
            .toSet()

        val hasClusterContent = clusterContentState.value != null
        val hasItemContent = clusterItemContentState.value != null
        if (!hasClusterContent && !hasItemContent) {
            clearViews()
            return
        }
        if (!hasItemContent && itemViewPool.isNotEmpty()) {
            itemViewPool.forEach(::deactivateViewInfo)
            itemViewPool.clear()
        }
        if (!hasClusterContent && clusterViewPool.isNotEmpty()) {
            clusterViewPool.forEach(::deactivateViewInfo)
            clusterViewPool.clear()
        }

        val keys = mutableSetOf<ViewKey<T>>()
        clusters.forEach { cluster ->
            if (shouldRenderAsCluster(cluster)) {
                if (hasClusterContent) {
                    keys.add(ViewKey.Cluster(cluster))
                }
            } else if (hasItemContent) {
                cluster.items.forEach { item ->
                    keys.add(ViewKey.Item(item))
                }
            }
        }

        val staleKeys = keysToViews.keys - keys
        staleKeys.forEach { key ->
            removeViewKey(key)
        }
    }

    private fun clearViews() {
        dirtyQueue.clear()
        flushDirtyKeysJob?.cancel()
        flushDirtyKeysJob = null
        keysToViews.values.forEach(::deactivateViewInfo)
        keysToViews.clear()
        itemViewPool.forEach(::deactivateViewInfo)
        itemViewPool.clear()
        clusterViewPool.forEach(::deactivateViewInfo)
        clusterViewPool.clear()
    }

    private fun createAndAddView(key: ViewKey<T>): ViewInfo<T> {
        val viewInfo = acquirePooledViewInfo(key) ?: createViewInfo(key)
        activateViewInfo(key, viewInfo)
        keysToViews[key] = viewInfo
        return viewInfo
    }

    private fun acquirePooledViewInfo(key: ViewKey<T>): ViewInfo<T>? {
        return when (key) {
            is ViewKey.Cluster -> clusterViewPool.takeFirstOrNull()
            is ViewKey.Item -> itemViewPool.takeFirstOrNull()
        }
    }

    private fun <E> ArrayDeque<E>.takeFirstOrNull(): E? {
        return if (isEmpty()) null else removeFirst()
    }

    private fun createViewInfo(key: ViewKey<T>): ViewInfo<T> {
        val keyState = mutableStateOf<ViewKey<T>?>(key)
        val view = InvalidatingComposeView(
            context,
            content = {
                when (val currentKey = keyState.value) {
                    is ViewKey.Cluster -> clusterContentState.value?.invoke(currentKey.cluster)
                    is ViewKey.Item -> clusterItemContentState.value?.invoke(currentKey.item)
                    null -> Unit
                }
            }
        )
        return ViewInfo(view = view, keyState = keyState)
    }

    private fun activateViewInfo(key: ViewKey<T>, viewInfo: ViewInfo<T>) {
        viewInfo.keyState.value = key
        viewInfo.cachedDescriptor = null
        viewInfo.descriptorDirty = true
        if (viewInfo.renderHandle != null) return
        viewInfo.renderHandle = viewRendererState.value.startRenderingView(viewInfo.view)
        viewInfo.view.onInvalidate = {
            invalidateDescriptor(viewInfo)
        }
    }

    private fun deactivateViewInfo(viewInfo: ViewInfo<T>) {
        viewInfo.renderHandle?.dispose()
        viewInfo.renderHandle = null
        viewInfo.view.onInvalidate = null
        viewInfo.keyState.value = null
        viewInfo.cachedDescriptor = null
        viewInfo.descriptorDirty = true
    }

    private fun removeViewKey(key: ViewKey<T>) {
        val viewInfo = keysToViews.remove(key) ?: return
        deactivateViewInfo(viewInfo)

        when (key) {
            is ViewKey.Cluster -> {
                if (!viewInfo.isDirty && clusterViewPool.size < CLUSTER_VIEW_POOL_SIZE) {
                    clusterViewPool.addLast(viewInfo)
                }
            }

            is ViewKey.Item -> {
                if (!viewInfo.isDirty && itemViewPool.size < ITEM_VIEW_POOL_SIZE) {
                    itemViewPool.addLast(viewInfo)
                }
            }
        }
    }

    private fun invalidateDescriptor(viewInfo: ViewInfo<T>) {
        if (viewInfo.keyState.value == null) return
        viewInfo.descriptorDirty = true
        if (!viewInfo.isDirty) {
            viewInfo.isDirty = true
            dirtyQueue.addLast(viewInfo)
        }
        scheduleDirtyFlush()
    }

    private fun scheduleDirtyFlush() {
        if (flushDirtyKeysJob?.isActive == true) return
        flushDirtyKeysJob = scope.launch {
            while (true) {
                awaitFrame()
                val batch = popDirtyBatch(DIRTY_KEY_BATCH_SIZE)
                if (batch.isEmpty()) break
                applyDirtyBatch(batch)
            }
            flushDirtyKeysJob = null
            if (dirtyQueue.isNotEmpty()) {
                scheduleDirtyFlush()
            }
        }
    }

    private fun popDirtyBatch(batchSize: Int): List<ViewInfo<T>> {
        if (dirtyQueue.isEmpty()) return emptyList()
        val batch = ArrayList<ViewInfo<T>>(minOf(batchSize, dirtyQueue.size))
        while (dirtyQueue.isNotEmpty() && batch.size < batchSize) {
            val viewInfo = dirtyQueue.removeFirst()
            viewInfo.isDirty = false
            if (viewInfo.keyState.value != null) {
                batch.add(viewInfo)
            }
        }
        return batch
    }

    private fun applyDirtyBatch(batch: List<ViewInfo<T>>) {
        batch.forEach { viewInfo ->
            val key = viewInfo.keyState.value ?: return@forEach
            if (keysToViews[key] !== viewInfo) return@forEach
            val marker = when (key) {
                is ViewKey.Cluster -> getMarker(key.cluster)
                is ViewKey.Item -> getMarker(key.item)
            }
            if (marker == null) {
                if (viewInfo.descriptorDirty && viewInfo.keyState.value != null) {
                    invalidateDescriptor(viewInfo)
                }
                return@forEach
            }
            marker.setIcon(descriptorFor(viewInfo))
            viewInfo.view.properties.anchor?.let { marker.setAnchor(it.x, it.y) }
            viewInfo.view.properties.zIndex?.let { marker.zIndex = it }
        }
    }

    private fun descriptorFor(viewInfo: ViewInfo<T>): BitmapDescriptor {
        if (viewInfo.cachedDescriptor == null || viewInfo.descriptorDirty) {
            viewInfo.cachedDescriptor = renderViewToBitmapDescriptor(viewInfo.view)
            viewInfo.descriptorDirty = false
        }
        return viewInfo.cachedDescriptor ?: fallbackDescriptor
    }

    override fun onBeforeClusterRendered(cluster: Cluster<T>, markerOptions: MarkerOptions) {
        super.onBeforeClusterRendered(cluster, markerOptions)

        if (clusterContentState.value != null) {
            val anchor = clusterContentAnchorState.value
            markerOptions.anchor(anchor.x, anchor.y)
            markerOptions.zIndex(clusterContentZIndexState.value)
        }
    }

    override fun getDescriptorForCluster(cluster: Cluster<T>): BitmapDescriptor {
        return if (clusterContentState.value != null) {
            val clusterKey = ViewKey.Cluster(cluster)
            val viewInfo = keysToViews[clusterKey]
                ?: createAndAddView(clusterKey)
            descriptorFor(viewInfo)
        } else {
            super.getDescriptorForCluster(cluster)
        }
    }

    override fun onBeforeClusterItemRendered(item: T, markerOptions: MarkerOptions) {
        super.onBeforeClusterItemRendered(item, markerOptions)

        if (clusterItemContentState.value != null) {
            val itemKey = ViewKey.Item(item)
            val viewInfo = keysToViews[itemKey]
                ?: createAndAddView(itemKey)
            markerOptions.icon(descriptorFor(viewInfo))

            val anchor = clusterItemContentAnchorState.value
            markerOptions.anchor(anchor.x, anchor.y)
            markerOptions.zIndex(clusterItemContentZIndexState.value)
        }
    }

    private fun renderViewToBitmapDescriptor(view: AbstractComposeView): BitmapDescriptor {
        val viewParent = view.parent as? ViewGroup ?: return fallbackDescriptor
        val widthSpec = View.MeasureSpec.makeMeasureSpec(viewParent.width, View.MeasureSpec.AT_MOST)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(viewParent.height, View.MeasureSpec.AT_MOST)
        if (view.isLayoutRequested || view.width == 0 || view.height == 0) {
            /* AndroidComposeView triggers LayoutNode's layout phase in the View draw phase,
               so trigger a draw to an empty canvas to force that when layout is pending */
            view.draw(fakeCanvas)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
        val bitmap = createBitmap(view.measuredWidth.takeIf { it > 0 } ?: 1,
            view.measuredHeight.takeIf { it > 0 } ?: 1)
        bitmap.applyCanvas {
            view.draw(this)
        }

        return BitmapDescriptorFactory.fromBitmap(bitmap)
    }

    private sealed class ViewKey<T : ClusterItem> {
        data class Cluster<T : ClusterItem>(
            val cluster: com.google.maps.android.clustering.Cluster<T>
        ) : ViewKey<T>()

        data class Item<T : ClusterItem>(
            val item: T
        ) : ViewKey<T>()
    }

    private class ViewInfo<T : ClusterItem>(
        val view: InvalidatingComposeView,
        val keyState: MutableState<ViewKey<T>?>,
        var renderHandle: ComposeUiViewRenderer.RenderHandle? = null,
        var cachedDescriptor: BitmapDescriptor? = null,
        var descriptorDirty: Boolean = true,
        var isDirty: Boolean = false,
    )

    /**
     * An [AbstractComposeView] that calls [onInvalidate] whenever the Compose render layer is
     * invalidated. Works by reporting invalidations from its inner AndroidComposeView.
     */
    private class InvalidatingComposeView(
        context: Context,
        private val content: @Composable () -> Unit,
    ) : AbstractComposeView(context) {

        val properties = ClusteringMarkerProperties()
        var onInvalidate: (() -> Unit)? = null

        @Composable
        override fun Content() {
            androidx.compose.runtime.LaunchedEffect(properties.anchor, properties.zIndex) {
                invalidate()
            }
            androidx.compose.runtime.CompositionLocalProvider(
                LocalClusteringMarkerProperties provides properties
            ) {
                content()
            }
        }

        override fun onDescendantInvalidated(child: View, target: View) {
            super.onDescendantInvalidated(child, target)
            onInvalidate?.invoke()
        }
    }

}
private const val ITEM_VIEW_POOL_SIZE = 256
private const val CLUSTER_VIEW_POOL_SIZE = 64
private const val DIRTY_KEY_BATCH_SIZE = 64
