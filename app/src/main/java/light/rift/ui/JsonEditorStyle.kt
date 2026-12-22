package light.rift.ui

import android.graphics.Color
import com.blacksquircle.ui.editorkit.model.ColorScheme

/**
 * 源码 JSON 编辑器配色（287 定版，290 抽共用）：自定义配置
 * 源码页与路由/节点自定义配置编辑页同一套——白天暖白卡配
 * 深炭符号+焦糖键名+苔藓绿字符串，夜间黑卡配暖白字同色系。
 */
fun jsonEditorColorScheme(night: Boolean): ColorScheme {
    return if (night) ColorScheme(
        textColor = Color.parseColor("#F3EDE4"),
        cursorColor = Color.parseColor("#E8A33D"),
        backgroundColor = Color.parseColor("#1E1E1E"),
        gutterColor = Color.parseColor("#1E1E1E"),
        gutterDividerColor = Color.parseColor("#3A3A3A"),
        gutterCurrentLineNumberColor = Color.parseColor("#E8A33D"),
        gutterTextColor = Color.parseColor("#8A9BA8"),
        selectedLineColor = Color.parseColor("#2A2113"),
        selectionColor = Color.parseColor("#4A3820"),
        suggestionQueryColor = Color.parseColor("#E8A33D"),
        findResultBackgroundColor = Color.parseColor("#4A3820"),
        delimiterBackgroundColor = Color.parseColor("#4A3820"),
        numberColor = Color.parseColor("#8FB4E8"),
        operatorColor = Color.parseColor("#D8CDBB"),
        keywordColor = Color.parseColor("#E8A33D"),
        typeColor = Color.parseColor("#E8B877"),
        langConstColor = Color.parseColor("#8FB4E8"),
        preprocessorColor = Color.parseColor("#E8A33D"),
        variableColor = Color.parseColor("#E8B877"),
        methodColor = Color.parseColor("#E8B877"),
        stringColor = Color.parseColor("#93B07C"),
        commentColor = Color.parseColor("#8A9BA8"),
        tagColor = Color.parseColor("#D8CDBB"),
        tagNameColor = Color.parseColor("#E8B877"),
        attrNameColor = Color.parseColor("#E8B877"),
        attrValueColor = Color.parseColor("#93B07C"),
        entityRefColor = Color.parseColor("#8FB4E8"),
    ) else ColorScheme(
        textColor = Color.parseColor("#494039"),
        cursorColor = Color.parseColor("#D97706"),
        backgroundColor = Color.parseColor("#FFFFFF"),
        gutterColor = Color.parseColor("#FFFFFF"),
        gutterDividerColor = Color.parseColor("#E7E2DA"),
        gutterCurrentLineNumberColor = Color.parseColor("#B45309"),
        gutterTextColor = Color.parseColor("#A79E8F"),
        selectedLineColor = Color.parseColor("#FFF8EE"),
        selectionColor = Color.parseColor("#F6E0C2"),
        suggestionQueryColor = Color.parseColor("#B45309"),
        findResultBackgroundColor = Color.parseColor("#FDEBD6"),
        delimiterBackgroundColor = Color.parseColor("#F6E0C2"),
        numberColor = Color.parseColor("#2F5DA3"),
        operatorColor = Color.parseColor("#494039"),
        keywordColor = Color.parseColor("#B45309"),
        typeColor = Color.parseColor("#C2703D"),
        langConstColor = Color.parseColor("#2F5DA3"),
        preprocessorColor = Color.parseColor("#B45309"),
        variableColor = Color.parseColor("#C2703D"),
        methodColor = Color.parseColor("#C2703D"),
        stringColor = Color.parseColor("#55703F"),
        commentColor = Color.parseColor("#8A9BA8"),
        tagColor = Color.parseColor("#494039"),
        tagNameColor = Color.parseColor("#C2703D"),
        attrNameColor = Color.parseColor("#C2703D"),
        attrValueColor = Color.parseColor("#55703F"),
        entityRefColor = Color.parseColor("#2F5DA3"),
    )
}
