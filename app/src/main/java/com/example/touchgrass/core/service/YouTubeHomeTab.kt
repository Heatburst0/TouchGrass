package com.example.touchgrass.core.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.example.touchgrass.core.manager.ShortsRules
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Moves YouTube off the Shorts player so leaving Shorts keeps the user in YouTube:
 * tap the bottom-nav Home tab (by label, then by the nav bar's first tab), then fall
 * back to Back presses (language-independent), and only then to the launcher.
 */
object YouTubeHomeTab {
    private const val LABEL = "Home"
    private const val NAV_BAR_ID = "pivot_bar"
    private const val MAX_NODES = 800
    private const val CLICK_ATTEMPTS = 12
    private const val RETRY_MS = 250L
    private const val BACK_ATTEMPTS = 3
    private const val BACK_SETTLE_MS = 400L

    enum class Result { TAB, BACK, LAUNCHER, NOT_IN_YOUTUBE }

    suspend fun navigate(
        service: AccessibilityService,
        isShortInFront: (AccessibilityNodeInfo) -> Boolean
    ): Result {
        repeat(CLICK_ATTEMPTS) {
            val root = service.rootInActiveWindow
            if (root != null && isYouTube(root) && click(root)) return Result.TAB
            delay(RETRY_MS)
        }
        if (!isYouTube(service.rootInActiveWindow)) return Result.NOT_IN_YOUTUBE
        repeat(BACK_ATTEMPTS) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(BACK_SETTLE_MS)
            val root = service.rootInActiveWindow
            if (root == null || !isYouTube(root)) return Result.LAUNCHER   // Back left YouTube
            if (!isShortInFront(root)) return Result.BACK
        }
        Timber.tag("ShortsTracker").w("Could not leave the Shorts player; going to the launcher")
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        return Result.LAUNCHER
    }

    private fun isYouTube(root: AccessibilityNodeInfo?) =
        root?.packageName?.toString() in ShortsRules.YOUTUBE_PACKAGES

    /** Returns true if a Home tab (or its clickable parent) accepted the click. */
    private fun click(root: AccessibilityNodeInfo): Boolean {
        val target = findByLabel(root) ?: findFirstNavTab(root) ?: return false
        var node: AccessibilityNodeInfo? = target
        while (node != null && !node.isClickable) node = node.parent
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    /** Last match in tree order: the bottom nav is laid out after the content above it. */
    private fun findByLabel(root: AccessibilityNodeInfo): AccessibilityNodeInfo? = walk(root).lastOrNull {
        val desc = it.contentDescription?.toString()?.trim()
        val text = it.text?.toString()?.trim()
        desc.equals(LABEL, ignoreCase = true) || text.equals(LABEL, ignoreCase = true)
    }

    /** Any language: the leftmost clickable tab in YouTube's bottom nav bar (Home). */
    private fun findFirstNavTab(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val bar = walk(root).firstOrNull { it.viewIdResourceName?.endsWith(NAV_BAR_ID) == true } ?: return null
        val bounds = Rect()
        return walk(bar).filter { it != bar && it.isClickable }
            .minByOrNull { node -> node.getBoundsInScreen(bounds); bounds.left }
    }

    private fun walk(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && out.size < MAX_NODES) {
            val node = stack.removeLast()
            out.add(node)
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.add(it) }
        }
        return out
    }
}
