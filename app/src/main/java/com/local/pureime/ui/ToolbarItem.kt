package com.local.pureime.ui

import com.local.pureime.R

/**
 * 可自定义放入顶部工具栏的工具项目录（同时驱动 4x3 功能中心宫格）。
 */
data class ToolbarTool(
    val id: String,
    val label: String,
    val desc: String,
    val iconRes: Int
)

object ToolbarCatalog {

    const val ID_NUMPAD = "keyboard"
    const val ID_EMOJI = "emoji"
    const val ID_CURSOR = "cursor"
    const val ID_TRANSLATE = "translate"
    const val ID_CLIPBOARD = "clipboard"
    const val ID_MIC = "mic"
    const val ID_VOICE_PANEL = "voice_panel"
    const val ID_SKIN = "skin"
    const val ID_PRIVATE = "private_phrases"
    const val ID_TRADITIONAL = "traditional"
    const val ID_SHRED = "shred"
    const val ID_SETTINGS = "settings"

    val ALL: List<ToolbarTool> = listOf(
        ToolbarTool(ID_NUMPAD, "数字键盘", "切换九宫格数字键盘", R.drawable.ic_tb_keyboard),
        ToolbarTool(ID_EMOJI, "全量表情", "全表情分类与搜索", R.drawable.ic_tb_emoji),
        ToolbarTool(ID_CURSOR, "精准光标", "上下左右/按词/首尾/滑轨", R.drawable.ic_tb_cursor),
        ToolbarTool(ID_TRANSLATE, "离线翻译", "简中=繁中 / 中文=英语", R.drawable.ic_tb_translate),
        ToolbarTool(ID_CLIPBOARD, "加密剪贴板", "真实加密历史与伪装护盾", R.drawable.ic_tb_clipboard),
        ToolbarTool(ID_MIC, "离线语音", "单击录音，长按大屏语音", R.drawable.ic_tb_mic),
        ToolbarTool(ID_VOICE_PANEL, "大屏语音", "弹出90秒长句波形面板", R.drawable.ic_tb_voice_panel),
        ToolbarTool(ID_SKIN, "7色皮肤", "原位零闪烁换肤", R.drawable.ic_tb_skin),
        ToolbarTool(ID_PRIVATE, "私密直输", "常用敏感短语直写上屏", R.drawable.ic_tb_private),
        ToolbarTool(ID_TRADITIONAL, "繁体输入", "一键切换繁体中文直出", R.drawable.ic_tb_traditional),
        ToolbarTool(ID_SHRED, "粉碎系统板", "一键覆写清空系统剪贴板", R.drawable.ic_tb_shred),
        ToolbarTool(ID_SETTINGS, "更多设置", "打开听写输入法主界面", R.drawable.ic_tb_settings)
    )

    val DEFAULT_IDS: List<String> = listOf(
        ID_NUMPAD,
        ID_EMOJI,
        ID_CURSOR,
        ID_TRANSLATE,
        ID_CLIPBOARD,
        ID_MIC
    )

    private val byIdMap: Map<String, ToolbarTool> = ALL.associateBy { it.id }

    fun byId(id: String): ToolbarTool? = byIdMap[id]

    fun sanitize(rawIds: List<String>): List<String> {
        val valid = rawIds.filter { it in byIdMap }.distinct()
        return if (valid.isEmpty()) DEFAULT_IDS else valid
    }
}
