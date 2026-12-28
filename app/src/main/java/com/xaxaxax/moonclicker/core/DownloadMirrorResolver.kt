package com.xaxaxax.moonclicker.core

import java.net.URI

/**
 * 扩展组件与引擎的下载线路模式。
 * 默认使用 [AUTO_MIRROR]，优先通过国内可访问的 GitHub 加速镜像拉取，自动回退直连，
 * 避免国内网络环境直连 GitHub 超时失败。
 */
enum class DownloadMirrorMode(
    val storageId: String,
    val label: String,
    val description: String,
) {
    AUTO_MIRROR(
        storageId = "auto_mirror",
        label = "AutoLua 官方源 / 加速镜像",
        description = "优先走 AutoLua 官方扩展源与国内加速镜像，失败自动切换并回退 GitHub 直链",
    ),
    CUSTOM(
        storageId = "custom",
        label = "第三方自定义源",
        description = "仅使用您填写的第三方直链/网盘/自建下载地址，不连接 GitHub",
    ),
    DIRECT(
        storageId = "direct",
        label = "GitHub 官方直链",
        description = "直接连接 GitHub 官方 Release（需可访问 GitHub 的网络）",
    );

    companion object {
        fun fromStorageId(id: String?): DownloadMirrorMode =
            entries.firstOrNull { it.storageId == id } ?: AUTO_MIRROR
    }
}

/**
 * 下载地址解析器：统一为 OCR 套件、皮卡鱼权重与自定义 URL 组件生成候选下载链路。
 */
object DownloadMirrorResolver {

    /** AutoLua 自建门户与扩展资源 API 地址（默认 https://hwsawf.asia，兼容 http 回退）。 */
    const val AUTOLUA_PORTAL_PRIMARY_URL = "https://hwsawf.asia"
    const val AUTOLUA_PORTAL_APEX_URL = "http://hwsawf.asia"

    val AUTOLUA_OCR_MIRROR_URLS: List<String> = listOf(
        "$AUTOLUA_PORTAL_PRIMARY_URL/extensions/ocr-pack-arm64-v8a-zip/download",
        "$AUTOLUA_PORTAL_PRIMARY_URL/api/v1/extensions/ocr-pack-arm64-v8a-zip/download",
        "$AUTOLUA_PORTAL_APEX_URL/extensions/ocr-pack-arm64-v8a-zip/download",
    )

    val AUTOLUA_PIKAFISH_MIRROR_URLS: List<String> = listOf(
        "$AUTOLUA_PORTAL_PRIMARY_URL/extensions/pikafish-nnue/download",
        "$AUTOLUA_PORTAL_PRIMARY_URL/api/v1/extensions/pikafish-nnue/download",
        "$AUTOLUA_PORTAL_APEX_URL/extensions/pikafish-nnue/download",
    )

    /** 按用户配置的资源站根地址生成 OCR 扩展包候选下载链接。 */
    fun portalOcrMirrorUrls(portalBaseUrl: String): List<String> {
        val base = portalBaseUrl.trim().trimEnd('/').takeIf { isValidHttpUrl(it) } ?: AUTOLUA_PORTAL_PRIMARY_URL
        return buildList {
            add("$base/extensions/ocr-pack-arm64-v8a-zip/download")
            add("$base/api/v1/extensions/ocr-pack-arm64-v8a-zip/download")
            addAll(AUTOLUA_OCR_MIRROR_URLS)
        }.distinct()
    }

    /** 按用户配置的资源站根地址生成皮卡鱼 NNUE 候选下载链接。 */
    fun portalPikafishMirrorUrls(portalBaseUrl: String): List<String> {
        val base = portalBaseUrl.trim().trimEnd('/').takeIf { isValidHttpUrl(it) } ?: AUTOLUA_PORTAL_PRIMARY_URL
        return buildList {
            add("$base/extensions/pikafish-nnue/download")
            add("$base/api/v1/extensions/pikafish-nnue/download")
            addAll(AUTOLUA_PIKAFISH_MIRROR_URLS)
        }.distinct()
    }

    /** 常用国内 GitHub Release 加速镜像前缀（按稳定性顺序依次回退）。 */
    val DEFAULT_GITHUB_MIRROR_PREFIXES: List<String> = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://mirror.ghproxy.com/",
    )

    fun isValidHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return !uri.host.isNullOrBlank()
    }

    fun isGitHubUrl(url: String): Boolean {
        if (!isValidHttpUrl(url)) return false
        val lower = url.trim().lowercase()
        return lower.startsWith("https://github.com/") ||
            lower.startsWith("https://raw.githubusercontent.com/") ||
            lower.startsWith("https://objects.githubusercontent.com/")
    }

    /**
     * 根据当前模式与自定义第三方 URL，生成按优先级排列的候选下载 URL 列表（去重）。
     */
    fun resolveCandidateUrls(
        officialUrl: String,
        mode: DownloadMirrorMode,
        customUrl: String = "",
        extraMirrorUrls: List<String> = emptyList(),
    ): List<String> {
        val cleanCustom = customUrl.trim()
        val cleanOfficial = officialUrl.trim()
        val result = LinkedHashSet<String>()

        when (mode) {
            DownloadMirrorMode.CUSTOM -> {
                if (isValidHttpUrl(cleanCustom)) {
                    result += cleanCustom
                } else {
                    // 未填写自定义地址时退回到加速镜像列表，避免空列表直接崩溃
                    appendMirrored(result, cleanOfficial, extraMirrorUrls)
                }
            }

            DownloadMirrorMode.AUTO_MIRROR -> {
                if (isValidHttpUrl(cleanCustom)) {
                    result += cleanCustom
                }
                appendMirrored(result, cleanOfficial, extraMirrorUrls)
            }

            DownloadMirrorMode.DIRECT -> {
                if (isValidHttpUrl(cleanOfficial)) {
                    result += cleanOfficial
                }
            }
        }
        return result.toList()
    }

    /** 将单个 URL（若为 GitHub 链接且开启加速）展开为镜像回退列表。 */
    fun expandSingleUrl(url: String, useMirrorForGitHub: Boolean): List<String> {
        val clean = url.trim()
        if (!isValidHttpUrl(clean)) return emptyList()
        if (!useMirrorForGitHub || !isGitHubUrl(clean)) return listOf(clean)
        val out = LinkedHashSet<String>()
        for (prefix in DEFAULT_GITHUB_MIRROR_PREFIXES) {
            out += prefix + clean
        }
        out += clean
        return out.toList()
    }

    private fun appendMirrored(
        out: MutableSet<String>,
        officialUrl: String,
        extraMirrorUrls: List<String>,
    ) {
        for (u in extraMirrorUrls) {
            if (isValidHttpUrl(u)) out += u.trim()
        }
        if (isValidHttpUrl(officialUrl)) {
            if (isGitHubUrl(officialUrl)) {
                for (prefix in DEFAULT_GITHUB_MIRROR_PREFIXES) {
                    out += prefix + officialUrl
                }
            }
            out += officialUrl
        }
    }
}
