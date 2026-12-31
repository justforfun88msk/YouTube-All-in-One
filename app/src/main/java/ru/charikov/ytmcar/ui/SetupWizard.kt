package ru.charikov.ytmcar.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.ConnectivityManager
import android.graphics.Typeface
import android.graphics.Color
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.charikov.ytmcar.video.VideoAudioLanguage
import ru.charikov.ytmcar.video.VideoQuality
import ru.charikov.ytmcar.vless.ExternalVpnDetector
import ru.charikov.ytmcar.vless.XrayManager
import ru.charikov.ytmcar.vless.YouTubeReachabilityProbe

/**
 * Four-step, resumable setup. VPN settings remain explicit; the account step presents the
 * existing user-initiated device-code flow directly in this dialog.
 */
class SetupWizard(
    private val activity: Activity,
    private val scope: CoroutineScope,
    initialStep: Int,
    private val callbacks: Callbacks
) {
    data class Callbacks(
        val persist: (step: Int, finished: Boolean) -> Unit,
        val skinIndex: () -> Int,
        val setSkin: (Int) -> Unit,
        val language: () -> VideoAudioLanguage,
        val setLanguage: (VideoAudioLanguage) -> Unit,
        val quality: () -> VideoQuality,
        val setQuality: (VideoQuality) -> Unit,
        val networkTransitioning: () -> Boolean,
        val authState: () -> WizardAuthPresentation.Snapshot,
        val onVpnSettings: () -> Unit,
        val onRequestAuth: () -> Unit,
        val onCancelAuthAttempt: () -> Unit
    )

    var currentStep: Int = SetupWizardRules.normalizeStep(initialStep)
        private set
    val isShowing: Boolean get() = dialog?.isShowing == true
    private var dialog: AlertDialog? = null
    private var stepJob: Job? = null
    private var childDialog: AlertDialog? = null

    fun show() {
        if (activity.isFinishing || activity.isDestroyed || isShowing) return
        callbacks.persist(currentStep, false)
        renderStep()
    }

    fun dismiss() {
        childDialog?.dismiss()
        childDialog = null
        stepJob?.cancel()
        stepJob = null
        dialog?.dismiss()
        dialog = null
    }

    private fun dp(value: Int): Int =
        (activity.resources.displayMetrics.density * value + 0.5f).toInt()

    private fun route(): SetupWizardRules.Route = when {
        XrayManager.isRunning -> SetupWizardRules.Route.BUILTIN_VPN
        ExternalVpnDetector.isExternalSystemVpnActive(activity) -> SetupWizardRules.Route.EXTERNAL_VPN
        else -> SetupWizardRules.Route.DIRECT
    }

    private fun networkSnapshot(): SetupWizardRules.NetworkSnapshot {
        val route = route()
        val networkHandle = try {
            (activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.activeNetwork?.networkHandle
        } catch (_: Exception) {
            null
        }
        return SetupWizardRules.NetworkSnapshot(
            route, networkHandle,
            XrayManager.currentEngineGeneration().takeIf { route == SetupWizardRules.Route.BUILTIN_VPN }
        )
    }

    private fun showChild(builder: AlertDialog.Builder) {
        childDialog?.dismiss()
        childDialog = builder.show()
    }

    private fun renderStep() {
        dismiss()
        if (activity.isFinishing || activity.isDestroyed) return
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            addView(content)
        }
        val title = when (currentStep) {
            1 -> "Подключение к YouTube"
            2 -> "Оформление"
            3 -> "Параметры видео"
            else -> "Аккаунт YouTube"
        }
        val d = AlertDialog.Builder(activity)
            .setTitle("Шаг ${currentStep} из 4 · $title")
            .setView(scroll)
            .setPositiveButton(if (currentStep == 4) "Готово" else "Далее", null)
            .setNegativeButton(if (currentStep == 1) "Позже" else "Назад", null)
            .setNeutralButton(if (currentStep == 1) null else "Позже", null)
            .create()
        dialog = d
        d.setOnDismissListener {
            if (dialog === d) {
                stepJob?.cancel()
                stepJob = null
                dialog = null
            }
        }
        d.setOnCancelListener {
            if (dialog === d && currentStep == 4) callbacks.onCancelAuthAttempt()
        }
        d.show()
        // Maximize the visual area on head units for previews, video options and QR.
        if (currentStep in 2..4) {
            val display = activity.resources.displayMetrics
            d.window?.setLayout(
                minOf((display.widthPixels * 0.96f).toInt(), dp(1000)),
                minOf((display.heightPixels * 0.94f).toInt(), dp(720))
            )
        }
        d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            if (currentStep == 4) callbacks.onCancelAuthAttempt()
            if (currentStep == 1) dismiss() else goTo(currentStep - 1)
        }
        if (currentStep > 1) d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (currentStep == 4) callbacks.onCancelAuthAttempt()
            dismiss()
        }
        val next = d.getButton(AlertDialog.BUTTON_POSITIVE)
        next.setOnClickListener { if (currentStep < 4) goTo(currentStep + 1) else finish() }
        when (currentStep) {
            1 -> networkStep(content, d, next)
            2 -> skinStep(content, next)
            3 -> languageStep(content, next)
            else -> authStep(content, d, next)
        }
    }

    private fun goTo(step: Int) {
        currentStep = SetupWizardRules.normalizeStep(step)
        callbacks.persist(currentStep, false)
        renderStep()
    }

    private fun finish() {
        callbacks.persist(currentStep, true)
        dismiss()
    }

    private fun openSettings(action: () -> Unit) {
        callbacks.persist(currentStep, false)
        dismiss()
        action()
    }

    private fun LinearLayout.paragraph(message: String, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = message
            textSize = 15f
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(8))
            this@paragraph.addView(this, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

    private fun LinearLayout.action(label: String, action: () -> Unit): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { action() }
        this@action.addView(this, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun networkStep(content: LinearLayout, d: AlertDialog, next: Button) {
        content.paragraph("Сначала проверим, открывается ли YouTube через действующее подключение. Если системный VPN ГУ уже работает, новый настраивать не нужно.")
        val status = content.paragraph("Проверяем…", bold = true)
        var checkedRoute: SetupWizardRules.NetworkSnapshot? = null
        var reachable = false
        lateinit var checkButton: Button
        lateinit var configureButton: Button
        lateinit var skipButton: Button

        fun check() {
            stepJob?.cancel()
            checkedRoute = null
            reachable = false
            next.isEnabled = false
            if (callbacks.networkTransitioning()) {
                status.text = "VPN ещё подключается. Дождитесь завершения и повторите проверку."
                checkButton.isEnabled = true
                configureButton.isEnabled = true
                skipButton.isEnabled = false
                return
            }
            val startSnapshot = networkSnapshot()
            val startRoute = startSnapshot.route
            status.text = "Проверяем: ${startRoute.label}…"
            checkButton.isEnabled = false
            configureButton.isEnabled = false
            skipButton.isEnabled = false
            stepJob = scope.launch {
                val result = if (startRoute == SetupWizardRules.Route.BUILTIN_VPN) {
                    YouTubeReachabilityProbe.probeViaLocalProxy()
                } else {
                    YouTubeReachabilityProbe.probeDirect()
                }
                if (dialog !== d || !d.isShowing) return@launch
                checkedRoute = startSnapshot
                reachable = result.reachable
                val currentSnapshot = networkSnapshot()
                val stable = SetupWizardRules.canProceedNetwork(
                    startSnapshot, currentSnapshot, result.reachable, callbacks.networkTransitioning()
                )
                status.text = when {
                    startSnapshot != currentSnapshot || callbacks.networkTransitioning() ->
                        "Подключение изменилось. Повторите проверку."
                    stable -> "✓ YouTube отвечает (${result.latencyMs} мс). ${startRoute.successMessage}\n" +
                        "Проверена доступность сайта, а не запуск ролика."
                    else -> "✗ YouTube не отвечает через ${startRoute.label.lowercase()}. " +
                        "Проверьте интернет, состояние VPN или выберите другой сервер." +
                        (if (result.httpCode > 0) " Код ответа: ${result.httpCode}." else "")
                }
                next.isEnabled = stable
                checkButton.isEnabled = true
                configureButton.isEnabled = true
                skipButton.isEnabled = !result.reachable
            }
        }

        checkButton = content.action("Проверить снова") { check() }
        configureButton = content.action("Настроить VPN") {
            openSettings(callbacks.onVpnSettings)
        }
        content.paragraph("В настройках встроенного VPN выберите VLESS или AmneziaWG, добавьте конфигурацию, выберите сервер и нажмите «Включить». Затем вернитесь в мастер и повторите проверку.")
        skipButton = content.action("Продолжить без успешной проверки") {
            showChild(AlertDialog.Builder(activity)
                .setTitle("Пока нет доступа к YouTube")
                .setMessage("Можно закончить настройку позже, но поиск, ролики и музыка могут не работать. Продолжить другие шаги?")
                .setPositiveButton("Продолжить") { _, _ -> goTo(2) }
                .setNegativeButton("Остаться", null))
        }
        next.setOnClickListener {
            if (SetupWizardRules.canProceedNetwork(checkedRoute, networkSnapshot(), reachable, callbacks.networkTransitioning())) goTo(2)
            else check()
        }
        check()
    }

    private fun skinStep(content: LinearLayout, next: Button) {
        content.paragraph("Выберите оформление. На макете показан экран плеера с цветами и элементами выбранной темы.")
        content.addView(WizardSkinPicker(
            activity,
            readSkinIndex = callbacks.skinIndex,
            writeSkinIndex = callbacks.setSkin,
            onValidityChanged = { next.isEnabled = it }
        ))
    }

    private fun languageStep(content: LinearLayout, next: Button) {
        content.paragraph("Укажите предпочтительный язык звуковой дорожки роликов. По умолчанию русский, даже если язык системы английский. Если выбранной дорожки нет, будет использована оригинальная, когда она доступна.")
        val status = content.paragraph("", bold = true)
        var languageSaved = true
        var qualitySaved = true
        fun updateNext() { next.isEnabled = languageSaved && qualitySaved }
        fun refresh(expected: VideoAudioLanguage? = null) {
            val selected = callbacks.language()
            languageSaved = expected == null || selected == expected
            status.text = if (languageSaved) "✓ Выбрано: ${selected.label}. Настройка сохранена."
            else "Не удалось сохранить язык. Выберите его ещё раз."
            updateNext()
        }
        content.action("Выбрать язык") {
            val list = VideoAudioLanguage.entries
            showChild(AlertDialog.Builder(activity)
                .setTitle("Язык звуковой дорожки")
                .setSingleChoiceItems(list.map { it.label }.toTypedArray(),
                    list.indexOf(callbacks.language())) { listDialog, which ->
                    listDialog.dismiss()
                    callbacks.setLanguage(list[which])
                    refresh(list[which])
                }
                .setNegativeButton("Отмена", null))
        }
        content.paragraph("Разрешение по умолчанию для видео", bold = true)
        content.paragraph("Рекомендуем 720p: хороший баланс детализации и нагрузки на мобильный интернет. Снижать до 480p или 360p имеет смысл при медленном интернете, чтобы ролик меньше прерывался; детализация при этом ухудшится. 1080p — больше деталей, но выше расход трафика.")
        val resolutionStatus = content.paragraph("", bold = true)
        lateinit var resolutionButton: Button
        fun refreshQuality(expected: VideoQuality? = null) {
            val selected = callbacks.quality()
            qualitySaved = selected in VideoQuality.USER_CHOICES && (expected == null || selected == expected)
            resolutionButton.text = "Разрешение по умолчанию: " + selected.recommendedLabel()
            resolutionStatus.text = if (qualitySaved) "✓ Выбрано: " + selected.shortLabel()
                else "Не удалось сохранить разрешение. Выберите его ещё раз."
            updateNext()
        }
        resolutionButton = content.action("Разрешение по умолчанию") {
            val choices = VideoQuality.USER_CHOICES
            showChild(AlertDialog.Builder(activity)
                .setTitle("Разрешение по умолчанию для видео")
                .setSingleChoiceItems(choices.map { it.recommendedLabel() }.toTypedArray(),
                    choices.indexOf(callbacks.quality())) { listDialog, which ->
                    listDialog.dismiss()
                    callbacks.setQuality(choices[which])
                    refreshQuality(choices[which])
                }
                .setNegativeButton("Отмена", null))
        }
        refresh()
        refreshQuality()
    }

    private fun authStep(content: LinearLayout, d: AlertDialog, next: Button) {
        content.paragraph("Войдите в свой аккаунт с телефона. Мастер сам дождётся подтверждения, переходить в настройки не нужно.")
        val status = content.paragraph("", bold = true)
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        content.addView(progress, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        val qrPanel = LinearLayout(activity).apply {
            orientation = if (activity.resources.configuration.screenWidthDp >= 600)
                LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val qrSize = dp(176)
        val qrImage = ImageView(activity).apply {
            contentDescription = "QR для подтверждения входа"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize).apply {
                gravity = Gravity.CENTER
                rightMargin = dp(10)
            }
        }
        qrPanel.addView(qrImage)
        val instructions = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (qrPanel.orientation == LinearLayout.HORIZONTAL)
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val address = instructions.paragraph("")
        val userCode = instructions.paragraph("", bold = true).apply {
            textSize = 30f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            gravity = Gravity.CENTER
            contentDescription = "Код подтверждения"
        }
        val expires = instructions.paragraph("")
        instructions.paragraph("Отсканируйте QR или откройте адрес вручную, введите код и подтвердите вход. Приложение автоматически проверяет ответ.")
        qrPanel.addView(instructions)
        content.addView(qrPanel)
        val detail = content.paragraph("")
        lateinit var request: Button
        lateinit var cancel: Button
        lateinit var later: Button
        var renderedTarget: String? = null
        fun refresh() {
            val state = callbacks.authState()
            val view = WizardAuthPresentation.view(state, SystemClock.elapsedRealtime())
            val screen = view.screen
            status.text = when (screen) {
                WizardAuthPresentation.Screen.GUEST -> "Аккаунт пока не подключён."
                WizardAuthPresentation.Screen.REQUESTING -> "Запрашиваем код входа…"
                WizardAuthPresentation.Screen.QR -> "Ожидаем подтверждения на телефоне…"
                WizardAuthPresentation.Screen.FINAL_CHECK -> "Срок кода истёк, проверяем ответ на последний запрос…"
                WizardAuthPresentation.Screen.CODE_EXPIRED -> "Срок действия кода истёк. Получите новый код."
                WizardAuthPresentation.Screen.CONFIRMED -> "✓ Вход подтверждён сервером. Аккаунт подключён."
                WizardAuthPresentation.Screen.SAVED -> "Сохранённый сеанс не истёк. Новый вход ещё не проверялся."
                WizardAuthPresentation.Screen.SAVED_EXPIRED -> "Срок действия сохранённого сеанса истёк. Войдите заново."
                WizardAuthPresentation.Screen.SAVED_UNKNOWN -> "Неизвестен срок действия сохранённого сеанса. Войдите заново."
                WizardAuthPresentation.Screen.FAILED -> "✗ Не удалось подтвердить вход."
            }
            if (state.hasCookies && state.oauth != SessionDiagnostics.OAuthState.VALID_LOCALLY)
                status.append("\nCookies сохранены для музыкальных функций. Для личных разделов видео нужен вход.")
            val code = view.code
            if (code != null) {
                val target = code.qrTarget
                if (renderedTarget != target) {
                    renderedTarget = target
                    val image = target?.let { runCatching { QrGenerator.generate(it, 384, 4) }.getOrNull() }
                    qrImage.setImageBitmap(image)
                    qrImage.visibility = if (image == null) View.GONE else View.VISIBLE
                }
                qrPanel.visibility = View.VISIBLE
                address.text = "На телефоне: " + target.orEmpty().substringBefore('?')
                userCode.text = code.userCode
                expires.text = "Код действителен ещё " + String.format(java.util.Locale.ROOT, "%d:%02d",
                    code.remainingSeconds(SystemClock.elapsedRealtime()) / 60L,
                    code.remainingSeconds(SystemClock.elapsedRealtime()) % 60L)
            } else {
                qrPanel.visibility = View.GONE
                qrImage.setImageDrawable(null)
                renderedTarget = null
                userCode.text = ""
            }
            progress.visibility = if (screen == WizardAuthPresentation.Screen.REQUESTING ||
                screen == WizardAuthPresentation.Screen.QR || screen == WizardAuthPresentation.Screen.FINAL_CHECK) View.VISIBLE else View.GONE
            detail.text = when (screen) {
                WizardAuthPresentation.Screen.CONFIRMED ->
                    "Получен действующий токен. Доступ к личным разделам проверяется YouTube при их открытии."
                WizardAuthPresentation.Screen.SAVED ->
                    "Можно использовать сохранённый вход. Смена аккаунта выполняется отдельно, а не в мастере."
                WizardAuthPresentation.Screen.FAILED -> state.detail.take(250) +
                    (if (view.canFinish) "\nПрежний сохранённый сеанс не удалён." else "")
                else -> ""
            }
            detail.visibility = if (detail.text.isEmpty()) View.GONE else View.VISIBLE
            request.text = when (screen) {
                WizardAuthPresentation.Screen.CODE_EXPIRED, WizardAuthPresentation.Screen.FAILED -> "Получить новый код"
                else -> "Получить код"
            }
            request.visibility = if (view.canRequest) View.VISIBLE else View.GONE
            request.isEnabled = view.canRequest
            cancel.visibility = if (state.phase == WizardAuthPresentation.Phase.REQUESTING ||
                state.phase == WizardAuthPresentation.Phase.WAITING) View.VISIBLE else View.GONE
            next.isEnabled = view.canFinish
            next.text = if (screen == WizardAuthPresentation.Screen.CONFIRMED) "Готово"
                else if (view.canFinish) "Сохранённый вход" else "Готово"
            later.text = if (state.oauth == SessionDiagnostics.OAuthState.ABSENT && !state.hasCookies)
                "Продолжить без входа" else "Завершить без новой авторизации"
        }
        request = content.action("Получить код") {
            val view = WizardAuthPresentation.view(callbacks.authState(), SystemClock.elapsedRealtime())
            if (view.canRequest) callbacks.onRequestAuth()
            refresh()
        }
        cancel = content.action("Отменить запрос") {
            callbacks.onCancelAuthAttempt()
            refresh()
        }
        later = content.action("Продолжить без входа") {
            callbacks.onCancelAuthAttempt()
            finish()
        }
        next.setOnClickListener {
            refresh()
            if (WizardAuthPresentation.view(callbacks.authState(), SystemClock.elapsedRealtime()).canFinish) finish()
        }
        refresh()
        stepJob = scope.launch {
            while (dialog === d && d.isShowing) {
                delay(500)
                if (dialog === d && d.isShowing) refresh()
            }
        }
    }
}
