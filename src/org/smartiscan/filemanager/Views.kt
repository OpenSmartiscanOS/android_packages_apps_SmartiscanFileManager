package org.smartiscan.filemanager

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.util.TypedValue
import android.view.*
import android.widget.*
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.ui.*
import org.smartiscan.ui.app.AlertDialog
import org.smartiscan.ui.app.MenuDialog
import org.smartiscan.ui.widget.*

internal const val FILL = -1
internal const val WRAP = -2
internal const val KEY = "app.filemanager."
internal const val DARK = 0xff333333.toInt()
internal const val GREY = 0xff999999.toInt()

internal fun Context.p(n: Int) = Design.px(this, n.toFloat())

internal fun Context.color(key: String, default: Int) =
    ThemeManager.from(this).getColor(KEY + key, default)

internal fun Context.icon(key: String) = ThemeManager.from(this).getDrawable(KEY + key)

internal fun Context.column() =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
    }

internal fun Context.line() =
    LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
    }

internal fun Context.label(
    t: String,
    size: Float = 40f,
    ink: Int = DARK,
    align: Int = Gravity.CENTER_VERTICAL,
) =
    TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_PX, Design.textPx(context, size))
        setTextColor(ink)
        typeface = Fonts.typeface(context, Fonts.WEIGHT_REGULAR)
        gravity = align
        setSingleLine()
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

internal fun Context.image(key: String, desc: String? = null) =
    ImageView(this).apply {
        contentDescription = desc
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val themed = context.icon(key)
        if (themed != null) setImageDrawable(themed)
        else {
            val fallback =
                when (key) {
                    "standard_icon_cancel" -> android.R.drawable.ic_menu_close_clear_cancel
                    "standard_icon_hignlight_multi_select" -> android.R.drawable.ic_menu_edit
                    "sorting_icon" -> android.R.drawable.ic_menu_sort_by_size
                    "ic_file_share" -> android.R.drawable.ic_menu_share
                    "ic_file_move" -> android.R.drawable.ic_menu_directions
                    "ic_file_copy" -> android.R.drawable.ic_menu_save
                    "ic_file_delete" -> android.R.drawable.ic_menu_delete
                    "ic_file_more" -> android.R.drawable.ic_menu_more
                    "checkbox_checked_all" -> android.R.drawable.checkbox_on_background
                    "checkbox_unchecked_all" -> android.R.drawable.checkbox_off_background
                    else -> 0
                }
            if (fallback != 0) {
                setImageResource(fallback)
                if (!key.startsWith("checkbox")) setColorFilter(DARK)
            }
        }
        isDuplicateParentStateEnabled = true
    }

internal fun Context.shape(ink: Int, radius: Int) =
    GradientDrawable().apply {
        setColor(ink)
        cornerRadius = p(radius).toFloat()
    }

internal fun LinearLayout.cell(
    view: View,
    width: Int = FILL,
    height: Int = WRAP,
    weight: Float = 0f,
) {
    addView(
        view,
        LinearLayout.LayoutParams(
            if (width > 0) context.p(width) else width,
            if (height > 0) context.p(height) else height,
            weight,
        ),
    )
}

internal fun Context.section(title: String) =
    label(title, 33.75f, 0x4c000000).apply {
        setPadding(p(30), 0, 0, 0)
        typeface = Fonts.typeface(context, Fonts.WEIGHT_BOLD)
        setBackgroundColor(color("section", 0xfff5f5f5.toInt()))
        minHeight = p(75)
    }

internal fun View.whiteRow() {
    background =
        RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x18000000),
            ColorDrawable(Color.WHITE),
            null,
        )
    setPadding(0, 0, 0, 0)
}

internal fun Context.divider() = View(this).apply { setBackgroundColor(0xffebebeb.toInt()) }

internal fun Activity.tip(message: String) =
    TipToast.makeText(this, message, TipToast.DURATION_SHORT, TipToast.STYLE_STANDARD).show(this)

internal fun Activity.menu(title: String, actions: List<String>, select: (Int) -> Unit) {
    MenuDialog(this).apply {
        setTitle(title)
        setItems(actions.toTypedArray()) { dialog, index ->
            dialog.dismiss()
            select(index)
        }
        setNegativeButton { dismiss() }
        show()
    }
}

internal fun Activity.ask(title: String, message: String, action: () -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(title)
        .setMessage(message)
        .setNegativeButton("取消", null)
        .setPositiveButton("确定") { _, _ -> action() }
        .show()
}

internal fun Activity.prompt(title: String, initial: String, action: (String) -> Unit) {
    val field =
        TextField(this).apply {
            setSingleLine()
            setText(initial)
            selectAll()
        }
    AlertDialog.Builder(this)
        .setTitle(title)
        .setView(field)
        .setNegativeButton("取消", null)
        .setPositiveButton("确定") { _, _ ->
            runCatching { action(leaf(field.text.toString())) }.onFailure { tip("文件名无效") }
        }
        .show()
}

internal fun Activity.popup(
    anchor: View,
    title: String?,
    items: List<String>,
    icons: List<String>,
    chosen: Int = -1,
    x: Int? = null,
    y: Int? = null,
    select: (Int) -> Unit,
) {
    val body =
        column().apply {
            background = shape(Color.WHITE, 25)
            clipToOutline = true
        }
    val width = p(if (x == null) 550 else 450)
    val pop =
        PopupWindow(body, width, WRAP, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = p(19).toFloat()
        }
    if (x != null) body.setPadding(0, p(20), 0, p(20))
    if (title != null) body.cell(section(title), FILL, 75)
    items.forEachIndexed { i, t ->
        if (i > 0) {
            if (x != null) body.cell(View(this), FILL, 22) else body.cell(divider(), FILL, 2)
        }
        val row =
            line().apply {
                whiteRow()
                if (i < icons.size) cell(image(icons[i]), if (x == null) 110 else 90, FILL)
                cell(
                    label(
                        t,
                        38f,
                        DARK,
                        if (icons.isEmpty()) Gravity.CENTER else Gravity.CENTER_VERTICAL,
                    ),
                    0,
                    FILL,
                    1f,
                )
                if (i == chosen) cell(image("sort_menu_list_selected"), 80, 80)
                setOnClickListener {
                    pop.dismiss()
                    select(i)
                }
            }
        body.cell(row, FILL, if (x == null) 110 else 90)
    }
    if (x != null && y != null) {
        val h = p(112 * items.size + 18)
        pop.showAtLocation(
            anchor,
            Gravity.TOP or Gravity.LEFT,
            x.coerceIn(0, (anchor.rootView.width - width).coerceAtLeast(0)),
            if (y + h > anchor.rootView.height) (y - h).coerceAtLeast(0) else y,
        )
    } else
        pop.showAsDropDown(
            anchor,
            if (title == null) (anchor.width - width) / 2 else anchor.width - width - p(12),
            p(9),
        )
}
