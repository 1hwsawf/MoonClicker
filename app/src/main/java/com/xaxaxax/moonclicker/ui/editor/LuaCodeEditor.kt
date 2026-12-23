package com.xaxaxax.moonclicker.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xaxaxax.moonclicker.ui.theme.MonoFontFamily

private data class LuaPalette(
    val background: Color,
    val gutterBackground: Color,
    val gutterText: Color,
    val border: Color,
    val text: Color,
    val keyword: Color,
    val builtinApi: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val operator: Color,
)

private fun luaPalette(dark: Boolean): LuaPalette = if (dark) {
    LuaPalette(
        background = Color(0xFF0F172A),
        gutterBackground = Color(0xFF1E293B),
        gutterText = Color(0xFF64748B),
        border = Color(0xFF334155),
        text = Color(0xFFE2E8F0),
        keyword = Color(0xFFC084FC),
        builtinApi = Color(0xFF38BDF8),
        string = Color(0xFF86EFAC),
        comment = Color(0xFF64748B),
        number = Color(0xFFFBBF24),
        operator = Color(0xFFF472B6),
    )
} else {
    LuaPalette(
        background = Color(0xFFF8FAFC),
        gutterBackground = Color(0xFFF1F5F9),
        gutterText = Color(0xFF94A3B8),
        border = Color(0xFFCBD5E1),
        text = Color(0xFF0F172A),
        keyword = Color(0xFF7C3AED),
        builtinApi = Color(0xFF0284C7),
        string = Color(0xFF15803D),
        comment = Color(0xFF64748B),
        number = Color(0xFFB45309),
        operator = Color(0xFFBE185D),
    )
}

private fun highlightLuaCode(code: String, palette: LuaPalette): AnnotatedString {
    val tokens = LuaSyntaxTokenizer.tokenize(code)
    return buildAnnotatedString {
        append(code)
        for (token in tokens) {
            val style = when (token.type) {
                LuaTokenType.KEYWORD -> SpanStyle(color = palette.keyword, fontWeight = FontWeight.SemiBold)
                LuaTokenType.BUILTIN_API -> SpanStyle(color = palette.builtinApi, fontWeight = FontWeight.Medium)
                LuaTokenType.STRING -> SpanStyle(color = palette.string)
                LuaTokenType.COMMENT -> SpanStyle(color = palette.comment)
                LuaTokenType.NUMBER -> SpanStyle(color = palette.number)
                LuaTokenType.OPERATOR -> SpanStyle(color = palette.operator)
            }
            addStyle(style, token.start, token.end)
        }
    }
}

private class LuaSyntaxVisualTransformation(
    private val palette: LuaPalette,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        return TransformedText(highlightLuaCode(text.text, palette), OffsetMapping.Identity)
    }
}

/**
 * 只读带行号与语法高亮的 Lua 源码预览器。
 */
@Composable
fun LuaHighlightedCodeViewer(
    code: String,
    modifier: Modifier = Modifier,
) {
    val palette = luaPalette(isSystemInDarkTheme())
    val highlighted = remember(code, palette) { highlightLuaCode(code, palette) }
    val lineCount = remember(code) { code.count { it == '\n' } + 1 }
    val lineNumbers = remember(lineCount) { (1..lineCount).joinToString("\n") }
    val codeStyle = TextStyle(
        fontFamily = MonoFontFamily,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        color = palette.text,
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.background)
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .verticalScroll(rememberScrollState()),
    ) {
        Text(
            text = lineNumbers,
            style = codeStyle.copy(color = palette.gutterText, textAlign = TextAlign.End),
            modifier = Modifier
                .background(palette.gutterBackground)
                .padding(horizontal = 8.dp, vertical = 10.dp)
                .width(34.dp),
        )
        Text(
            text = highlighted,
            style = codeStyle,
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 10.dp),
        )
    }
}

/**
 * 内置轻量级 Lua 代码编辑器（M5-1）：
 * - 实时 Lua 语法高亮（关键字、MoonClicker 内置 API、字符串、注释、数字、运算符）；
 * - 左侧同步行号栏；
 * - 回车自动缩进（`then`/`do`/`function`/`else`/`repeat`/`{` 自动缩进）与一键 Tab 缩进；
 * - 撤销 / 重做历史栈；
 * - 底部横向 MoonClicker 常用 API 快捷补全栏。
 */
@Composable
fun LuaCodeEditor(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = isSystemInDarkTheme()
    val palette = remember(dark) { luaPalette(dark) }
    val visualTransformation = remember(palette) { LuaSyntaxVisualTransformation(palette) }
    val history = remember { LuaUndoHistory(initialText = value, initialCursor = value.length) }
    var historyTick by remember { mutableIntStateOf(0) }
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(text = value, selection = TextRange(value.length)))
    }

    // 外部重置源码时同步编辑器与撤销栈
    LaunchedEffect(value) {
        if (value != fieldValue.text) {
            fieldValue = TextFieldValue(text = value, selection = TextRange(value.length))
            history.reset(value, value.length)
            historyTick++
        }
    }

    val lineCount = remember(fieldValue.text) { fieldValue.text.count { it == '\n' } + 1 }
    val lineNumbers = remember(lineCount) { (1..lineCount).joinToString("\n") }
    val codeStyle = TextStyle(
        fontFamily = MonoFontFamily,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = palette.text,
    )

    val applySnapshot: (LuaEditorSnapshot, Boolean) -> Unit = { snap, recordHistory ->
        fieldValue = TextFieldValue(text = snap.text, selection = TextRange(snap.cursor))
        if (recordHistory) {
            history.push(snap.text, snap.cursor)
            historyTick++
        }
        if (snap.text != value) {
            onValueChange(snap.text)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 顶部工具栏：撤销 / 重做 / 缩进 / 行数统计
        Surface(
            tonalElevation = 1.dp,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 读取 historyTick 确保撤销/重做按钮可用状态及时重组
                    val canUndo = historyTick >= 0 && history.canUndo
                    val canRedo = historyTick >= 0 && history.canRedo
                    IconButton(
                        onClick = {
                            history.undo()?.let { snap ->
                                historyTick++
                                applySnapshot(snap, false)
                            }
                        },
                        enabled = canUndo,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "撤销")
                    }
                    IconButton(
                        onClick = {
                            history.redo()?.let { snap ->
                                historyTick++
                                applySnapshot(snap, false)
                            }
                        },
                        enabled = canRedo,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "重做")
                    }
                    TextButton(
                        onClick = {
                            val snap = LuaAutoIndent.insertTab(
                                text = fieldValue.text,
                                selectionStart = fieldValue.selection.start,
                                selectionEnd = fieldValue.selection.end,
                            )
                            applySnapshot(snap, true)
                        },
                    ) {
                        Text("Tab", fontFamily = MonoFontFamily)
                    }
                }
                Text(
                    text = "$lineCount 行 · ${fieldValue.text.length} 字符",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
        }

        // 编辑器主体：行号栏 + 语法高亮编辑区
        val verticalScroll = rememberScrollState()
        val horizontalScroll = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 440.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.background)
                .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                .verticalScroll(verticalScroll)
                .heightIn(min = 240.dp),
        ) {
            Text(
                text = lineNumbers,
                style = codeStyle.copy(color = palette.gutterText, textAlign = TextAlign.End),
                modifier = Modifier
                    .background(palette.gutterBackground)
                    .padding(horizontal = 8.dp, vertical = 10.dp)
                    .width(36.dp),
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(horizontalScroll)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
            ) {
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { incoming ->
                        val prevText = fieldValue.text
                        val prevCursor = fieldValue.selection.start
                        // 拦截单次回车输入，自动补齐缩进
                        val isSingleNewline = incoming.text.length == prevText.length + 1 &&
                            incoming.selection.collapsed &&
                            incoming.selection.start == prevCursor + 1 &&
                            incoming.text.getOrNull(prevCursor) == '\n'
                        if (isSingleNewline) {
                            val indented = LuaAutoIndent.applyNewlineIndent(prevText, prevCursor)
                            applySnapshot(indented, true)
                        } else {
                            fieldValue = incoming
                            if (incoming.text != prevText) {
                                history.push(incoming.text, incoming.selection.end)
                                historyTick++
                                onValueChange(incoming.text)
                            }
                        }
                    },
                    textStyle = codeStyle,
                    cursorBrush = SolidColor(palette.builtinApi),
                    visualTransformation = visualTransformation,
                    modifier = Modifier
                        .fillMaxWidth()
                        .width(IntrinsicSize.Max),
                )
            }
        }

        // 底部常用 MoonClicker API 快捷补全栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (item in LUA_QUICK_SNIPPETS) {
                AssistChip(
                    onClick = {
                        val snap = LuaAutoIndent.insertSnippet(
                            text = fieldValue.text,
                            selectionStart = fieldValue.selection.start,
                            selectionEnd = fieldValue.selection.end,
                            snippet = item.insertText,
                            cursorBackOffset = item.cursorBackOffset,
                        )
                        applySnapshot(snap, true)
                    },
                    label = {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                        )
                    },
                )
            }
        }
    }
}
