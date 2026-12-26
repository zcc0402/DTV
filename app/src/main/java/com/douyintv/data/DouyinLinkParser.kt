package com.douyintv.data

/**
 * Pure parser for extracting playable Douyin share URLs from raw mobile share copy-paste text
 * (e.g. "5.12 复制打开抖音... https://v.douyin.com/iRNBho6/ ...") or direct douyin.com URLs.
 */
object DouyinLinkParser {

    private val DOUYIN_URL_REGEX = Regex(
        """https?://(?:[a-zA-Z0-9-]+\.)?(?:douyin\.com|iesdouyin\.com)/[^\s"'<>]+""",
        RegexOption.IGNORE_CASE
    )

    fun extractDouyinUrl(rawInput: String): String? {
        val match = DOUYIN_URL_REGEX.find(rawInput.trim()) ?: return null
        return match.value.trimEnd('.', ',', ';', ')', ']', '}', '，', '。', '！', '？')
    }

    fun isDouyinLink(rawInput: String): Boolean = extractDouyinUrl(rawInput) != null
}
