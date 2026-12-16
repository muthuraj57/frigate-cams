package com.muthuraj.cams.ui

import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIStatusBarAnimation
import platform.UIKit.UIStatusBarStyle
import platform.UIKit.UIStatusBarStyleDarkContent
import platform.UIKit.UIStatusBarStyleLightContent
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIColor
import platform.UIKit.UIViewController
import platform.UIKit.addChildViewController
import platform.UIKit.didMoveToParentViewController

/**
 * Status bar state of the app (main thread): [dark] = the in-app theme (system / light /
 * dark override), [hidden] = fullscreen video (status bar hidden; the home indicator stays,
 * see [CamsRootViewController]). [CamsRootViewController] reads it.
 */
object IosSystemBars {
    var dark: Boolean = false
        private set
    var hidden: Boolean = false
        private set

    private var root: CamsRootViewController? = null

    internal fun attach(controller: CamsRootViewController) {
        root = controller
        apply()
    }

    fun setDark(value: Boolean) {
        if (value == dark) return
        dark = value
        apply()
    }

    fun setHidden(value: Boolean) {
        if (value == hidden) return
        hidden = value
        apply()
    }

    private fun apply() {
        val r = root ?: return
        // no overrideUserInterfaceStyle: it would feed back into isSystemInDarkTheme() and pin
        // the "System" theme to whatever was set first
        r.setNeedsStatusBarAppearanceUpdate()
    }
}

/**
 * Root view controller hosting the Compose controller as a child, so the status bar style
 * (light/dark content from the in-app theme) and visibility (hidden in fullscreen) can be controlled: ComposeUIViewController doesn't expose them.
 */
@OptIn(ExperimentalForeignApi::class)
class CamsRootViewController(private val content: UIViewController) : UIViewController(nibName = null, bundle = null) {
    override fun viewDidLoad() {
        super.viewDidLoad()
        addChildViewController(content)
        content.view.setFrame(view.bounds)
        content.view.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        // behind the Compose canvas: what a video's interop hole shows where no player has a
        // frame yet (player views are transparent until their first frame) - black, not white
        view.backgroundColor = UIColor.blackColor
        content.view.backgroundColor = UIColor.blackColor
        view.addSubview(content.view)
        content.didMoveToParentViewController(this)
        IosSystemBars.attach(this)
    }

    override fun preferredStatusBarStyle(): UIStatusBarStyle =
        if (IosSystemBars.dark) UIStatusBarStyleLightContent else UIStatusBarStyleDarkContent

    override fun prefersStatusBarHidden(): Boolean = IosSystemBars.hidden

    // No prefersHomeIndicatorAutoHidden override: it is declared in a UIKit category, which
    // Kotlin/Native exposes as an extension (not overridable). The home indicator stays.

    override fun preferredStatusBarUpdateAnimation(): UIStatusBarAnimation = UIStatusBarAnimation.UIStatusBarAnimationFade
}
