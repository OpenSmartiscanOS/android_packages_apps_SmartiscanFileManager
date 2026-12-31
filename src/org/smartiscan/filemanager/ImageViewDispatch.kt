package org.smartiscan.filemanager

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Parcel

internal const val MAX_GRANTS = 128
private const val MAX_IMAGE_VIEW_BYTES = 64 * 1024
private const val GALLERY = "org.smartiscan.gallery"
private const val IMAGE_LIST_V1 = "org.smartiscan.gallery.FILE_MANAGER_IMAGE_LIST_V1"

private fun ResolveInfo.sameRank(other: ResolveInfo): Boolean =
    priority == other.priority && preferredOrder == other.preferredOrder && isDefault == other.isDefault

/** Resolve the same single-image request Android would receive from the user tap. */
internal fun preferredImageGallery(context: Context, single: Intent): ComponentName? {
    val pm = context.packageManager
    val flags = PackageManager.ResolveInfoFlags.of(
        (PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_META_DATA).toLong()
    )
    val result = pm.resolveActivity(single, flags) ?: return null
    val target = result.activityInfo ?: return null
    if (target.packageName != GALLERY || !target.exported ||
        target.metaData?.getBoolean(IMAGE_LIST_V1) != true ||
        pm.checkSignatures(context.packageName, target.packageName) != PackageManager.SIGNATURE_MATCH
    ) return null

    val candidates = pm.queryIntentActivities(single, flags).filter { candidate ->
        val info = candidate.activityInfo ?: return@filter false
        info.enabled && info.applicationInfo.enabled &&
            (info.exported || info.applicationInfo.uid == context.applicationInfo.uid) &&
            (info.permission == null ||
                context.checkSelfPermission(info.permission) == PackageManager.PERMISSION_GRANTED)
    }
    val first = candidates.firstOrNull() ?: return null
    // If the manifest's ranking alone picks a winner, keep the ordinary single-image path.
    if (!first.sameRank(result) || candidates.none {
        it.sameRank(result) && it.activityInfo.packageName != target.packageName
    } || candidates.none {
        it.activityInfo.packageName == target.packageName && it.activityInfo.name == target.name
    }) return null
    return ComponentName(target.packageName, target.name)
}

/** Choose nearby usable entries in both directions, preserving the order the user saw. */
internal fun <T> imageViewWindow(
    ordered: List<T>,
    selected: T,
    limit: Int,
    usable: (T) -> Boolean,
): List<T> {
    val distinct = ordered.distinct()
    val center = distinct.indexOf(selected)
    if (center < 0 || limit < 2) return emptyList()
    val window = ArrayDeque<T>().apply { add(selected) }
    var left = center - 1
    var right = center + 1
    while (window.size < limit && (left >= 0 || right < distinct.size)) {
        while (left >= 0) {
            val item = distinct[left--]
            if (usable(item)) {
                window.addFirst(item)
                break
            }
        }
        if (window.size == limit) break
        while (right < distinct.size) {
            val item = distinct[right++]
            if (usable(item)) {
                window.addLast(item)
                break
            }
        }
    }
    return window.toList()
}

/** Return the closest [count] entries including the selected item. */
internal fun imageViewRange(size: Int, selectedIndex: Int, count: Int): IntRange {
    require(selectedIndex in 0 until size && count in 1..size)
    val start = (selectedIndex - count / 2).coerceIn(0, size - count)
    return start until start + count
}

internal fun imageListIntent(single: Intent, target: ComponentName, images: List<Uri>): Intent? {
    val index = images.indexOf(single.data)
    if (index < 0 || images.size !in 2..MAX_GRANTS || images.distinct().size != images.size) return null
    var low = 2
    var high = images.size
    var largest: Intent? = null
    while (low <= high) {
        val count = (low + high) / 2
        val range = imageViewRange(images.size, index, count)
        val clip = ClipData("图片", arrayOf("image/*"), ClipData.Item(images[range.first]))
        for (i in range.first + 1..range.last) clip.addItem(ClipData.Item(images[i]))
        val candidate = Intent(single).setComponent(target).apply { clipData = clip }
        val parcel = Parcel.obtain()
        val bytes = try {
            candidate.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
        if (bytes <= MAX_IMAGE_VIEW_BYTES) {
            largest = candidate
            low = count + 1
        } else {
            high = count - 1
        }
    }
    return largest
}
