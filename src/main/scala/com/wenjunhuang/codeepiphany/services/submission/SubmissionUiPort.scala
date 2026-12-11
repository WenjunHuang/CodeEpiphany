package com.wenjunhuang.codeepiphany.services.submission

import cats.effect.IO
import com.wenjunhuang.codeepiphany.model.CodeDojo
import com.wenjunhuang.codeepiphany.services.WebPreviewRequest
import org.typelevel.ci.CIString
import scodec.bits.ByteVector

enum ConsoleReportLevel {
  case Info
  case Error
}

final case class SubmissionConsoleMessage(
  level: ConsoleReportLevel,
  dojo: CodeDojo,
  text: String,
  detailLinkLabel: Option[String],
  detailPreview: Option[WebPreviewRequest]
)

enum VerificationPageSource {
  case RemoteUrl(url: String, cookieHost: CIString)
  case LocalResource(rootResourcePath: String, entryPath: String)
}

final case class VerificationThemeContext(
  panelBackgroundRgba: String,
  isDarkMode: Boolean
)

final case class BrowserVerificationRequest(
  dojo: CodeDojo,
  pageSource: VerificationPageSource,
  titleKey: String,
  cancelledKey: String,
  buildInjectionScript: (VerificationThemeContext, String => String) => String,
  hideUntilLoaded: Boolean = true,
  width: Int = 400,
  height: Int = 400
)

object BrowserVerificationRequest {
  def cloudflareTurnstile(
    dojo: CodeDojo,
    submitPageUrl: String,
    titleKey: String,
    cancelledKey: String,
    containerSelector: String,
    siteKey: String,
    extraPreludeJs: String,
    resultExprJs: String,
    logLabel: String
  ): BrowserVerificationRequest =
    BrowserVerificationRequest(
      dojo = dojo,
      pageSource = VerificationPageSource.RemoteUrl(submitPageUrl, dojo.domain),
      titleKey = titleKey,
      cancelledKey = cancelledKey,
      hideUntilLoaded = true,
      buildInjectionScript = (theme, injectCallback) => {
        val prelude = if extraPreludeJs.nonEmpty then s"\n   $extraPreludeJs" else ""
        s"""
           |document.documentElement.style = "overflow: hidden;";
           |const node = document.querySelector("$containerSelector");
           |if (node != null) {
           |   node.parentElement.removeChild(node);
           |   const mask = document.createElement("div");
           |   mask.setAttribute("id","cf-turnstile-mask");
           |   mask.style = "position: fixed; top: 0; left: 0; width: 100vw; height: 100vh; background-color: ${theme.panelBackgroundRgba}; z-index: 9999;display: flex; align-items: center; justify-content: center;";
           |   document.body.append(mask);
           |   const csrf = document.querySelector("input[name='csrf_token']").value;$prelude
           |   turnstile.render('#cf-turnstile-mask', {
           |      sitekey: '$siteKey',
           |      theme: ${if theme.isDarkMode then "'dark'" else "'light'"},
           |      callback: function(turnstile) {
           |        const result = $resultExprJs;
           |        console.log("$logLabel" , result);
           |        ${injectCallback("result")}
           |   }});
           |}
           |""".stripMargin
      }
    )
}

final case class ImageCaptchaRequest(
  dojo: CodeDojo,
  imageBytes: ByteVector,
  titleKey: String,
  cancelledKey: String
)

trait SubmissionUiPort {
  def reportSubmissionResult(message: SubmissionConsoleMessage): IO[Unit]
  def openWebPreview(request: WebPreviewRequest): IO[Unit]
  def requestBrowserVerification(request: BrowserVerificationRequest): IO[String]
  def requestImageCaptcha(request: ImageCaptchaRequest): IO[String]
}
