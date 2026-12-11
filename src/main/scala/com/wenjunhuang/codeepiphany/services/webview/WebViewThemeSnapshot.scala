package com.wenjunhuang.codeepiphany.services.webview

import java.awt.Color

final case class WebViewPadding(top: Int, right: Int, bottom: Int, left: Int) {
  def cssValue: String = s"${top}px ${right}px ${bottom}px ${left}px"
}

/** Immutable snapshot of IDE theme tokens required to render WebView stylesheets without querying
  * IntelliJ global singletons inline.
  */
final case class WebViewThemeSnapshot(
  backgroundColor: Color,
  foregroundColor: Color,
  panelBackground: Color,
  linkActiveForegroundColor: Color,
  separatorColor: Color,
  fontName: String,
  fontSize: Int,
  lineHeight: Double,
  bodyPadding: Option[WebViewPadding] = None,
  overlayScrollbarStyle: String = ""
) {
  def isDarkMode: Boolean =
    WebViewThemeSnapshot.isDarkBackground(backgroundColor)

  def contrastedForeground: Color =
    WebViewThemeSnapshot.contrast(foregroundColor, 1.2)
}

object WebViewThemeSnapshot {
  private def clampChannel(value: Double): Int =
    math.max(0.0, math.min(255.0, value)).toInt

  /** Relative luminance check: 0.299R + 0.587G + 0.114B < 0.5 is dark mode. */
  def isDarkBackground(backgroundColor: Color): Boolean = {
    val luminance =
      (0.299 * backgroundColor.getRed + 0.587 * backgroundColor.getGreen + 0.114 * backgroundColor.getBlue) / 255.0
    luminance < 0.5
  }

  /** Linear contrast adjustment matching IntelliJ's color contrast helper. */
  def contrast(color: Color, coefficient: Double): Color =
    new Color(
      clampChannel(coefficient * (color.getRed - 128) + 128),
      clampChannel(coefficient * (color.getGreen - 128) + 128),
      clampChannel(coefficient * (color.getBlue - 128) + 128),
      color.getAlpha
    )

  def webRgba(color: Color, alpha: Double): String =
    s"rgba(${color.getRed}, ${color.getGreen}, ${color.getBlue}, $alpha)"

  def webRgba(color: Color): String =
    webRgba(color, color.getAlpha.toDouble / 255.0)
}
