package com.maishayamin.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.provider.ContactsContract
import android.provider.MediaStore
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private val prefs by lazy { getSharedPreferences("maisha_yamin", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var busy = false

    // টানা কথোপকথন চালু আছে কি না
    private var conversation = false

    // প্রাকৃতিক গলা (ক্লাউড) সংক্রান্ত
    private var speakId = 0
    private var audioTrack: AudioTrack? = null
    private var cloudFails = 0
    private var lastInfo = ""
    private var ttsModelCache: List<String>? = null

    private lateinit var statusView: TextView
    private lateinit var typeInput: EditText

    private val history = mutableListOf<Pair<String, String>>()

    private val idleText = "চালু করতে বড় বাটনে দুবার ট্যাপ করুন"

    // ---------- সেটিংস ----------

    private fun persona(): String = prefs.getString("persona", "Maisha") ?: "Maisha"
    private fun lang(): String = prefs.getString("lang", "bn") ?: "bn"
    private fun age(): String = prefs.getString("age", "20") ?: "20"
    private fun apiKey(): String = (prefs.getString("key", "") ?: "").trim()
    private fun model(): String =
        (prefs.getString("model", "gemini-flash-latest") ?: "gemini-flash-latest").trim()

    private fun displayName(): String = if (persona() == "Yamin") "ইয়ামিন" else "মাইশা"

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            sb.append(
                when (c) {
                    in '০'..'৯' -> '0' + (c - '০')
                    in '०'..'९' -> '0' + (c - '०')
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    // ---------- জীবনচক্র ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        tts = TextToSpeech(this, this)
        handleLaunchIntent(intent)
        if (apiKey().isEmpty()) {
            setStatus("প্রথমে ওপরের সেটিংসে Gemini API key বসিয়ে \"সংরক্ষণ করুন\" চাপুন।")
        }
    }

    private fun handleLaunchIntent(i: Intent?) {
        if (i != null && i.getBooleanExtra("stop_call", false)) {
            i.removeExtra("stop_call")
            if (conversation) stopConversation(idleText)
            return
        }
        if (i != null && i.getBooleanExtra("vol_toggle", false)) {
            i.removeExtra("vol_toggle")
            handler.postDelayed({
                if (conversation) {
                    stopConversation("বন্ধ করলাম। আবার চালু করতে ভলিউম দুবার চাপুন।")
                } else {
                    startConversation()
                }
            }, 500)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    // অ্যাপ থেকে বের হলেও কথা চলবে; Back চাপলে বন্ধ না হয়ে পেছনে যাবে
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (conversation) moveTaskToBack(true) else super.onBackPressed()
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var errorCount = 0

    private fun beginCall() {
        try {
            val i = Intent(this, CallService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "maisha:call")
                .apply { acquire(2 * 60 * 60 * 1000L) }
        } catch (e: Exception) {
            setStatus("পেছনে চালু রাখা যাচ্ছে না।")
        }
    }

    private fun endCall() {
        stopService(Intent(this, CallService::class.java))
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun listenAgain(delayMs: Long) {
        handler.postDelayed({
            if (conversation && !busy) startListening()
        }, delayMs)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        endCall()
        stopAudio()
        tts?.stop()
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }

    // ---------- স্ক্রিন ----------

    private lateinit var rootLayout: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var titleView: TextView
    private lateinit var taglineView: TextView
    private lateinit var orb: OrbView
    private lateinit var chatBox: LinearLayout
    private lateinit var pM: TextView
    private lateinit var pY: TextView
    private lateinit var lBn: TextView
    private lateinit var lHi: TextView
    private lateinit var saveButton: Button
    private lateinit var sendBtn: TextView

    private fun c(s: String): Int = Color.parseColor(s)

    // মাইশার প্রোফাইল ছবি (res/drawable-nodpi/profile_maisha.jpg), না থাকলে ছবি ছাড়াই চলবে
    private val avatarBitmap: Bitmap? by lazy {
        try {
            val id = resources.getIdentifier("profile_maisha", "drawable", packageName)
            if (id != 0) BitmapFactory.decodeResource(resources, id) else null
        } catch (e: Exception) {
            null
        }
    }

    private fun themeColors(): IntArray =
        if (persona() == "Yamin") intArrayOf(c("#2979FF"), c("#00E5FF"), c("#7C4DFF"))
        else intArrayOf(c("#FF3D9A"), c("#FFC857"), c("#B388FF"))

    private fun bgColors(): IntArray =
        if (persona() == "Yamin") intArrayOf(c("#04070F"), c("#0A1A3A"), c("#062B3F"))
        else intArrayOf(c("#0B0414"), c("#2A0A3A"), c("#3B0A2E"))

    private fun glass(
        radius: Int = 20,
        fill: String = "#1AFFFFFF",
        stroke: String = "#33FFFFFF"
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radius).toFloat()
        setColor(c(fill))
        setStroke(dp(1), c(stroke))
    }

    private fun accentBg(radius: Int = 24): GradientDrawable {
        val th = themeColors()
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(th[0], th[2])
        ).apply { cornerRadius = dp(radius).toFloat() }
    }

    private fun stylePill(v: TextView, selected: Boolean) {
        if (selected) {
            v.background = accentBg(22)
            v.setTextColor(Color.WHITE)
            v.typeface = Typeface.DEFAULT_BOLD
        } else {
            v.background = glass(22)
            v.setTextColor(c("#B3FFFFFF"))
            v.typeface = Typeface.DEFAULT
        }
    }

    private fun makePill(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(11), dp(8), dp(11))
    }

    private fun styleEdit(e: EditText) {
        e.setTextColor(Color.WHITE)
        e.setHintTextColor(c("#80FFFFFF"))
        e.background = glass(14)
        e.setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    private fun styleButton(b: Button) {
        b.setTextColor(Color.WHITE)
        b.stateListAnimator = null
        b.background = accentBg(24)
    }

    private fun refreshPills() {
        stylePill(pM, persona() != "Yamin")
        stylePill(pY, persona() == "Yamin")
        stylePill(lBn, lang() != "hi")
        stylePill(lHi, lang() == "hi")
    }

    private fun applyTheme() {
        val th = themeColors()
        rootLayout.background =
            GradientDrawable(GradientDrawable.Orientation.TL_BR, bgColors())
        titleView.paint.shader = LinearGradient(
            0f, 0f, dp(260).toFloat(), 0f,
            intArrayOf(th[1], Color.WHITE, th[0]), null, Shader.TileMode.CLAMP
        )
        titleView.invalidate()
        taglineView.setTextColor(th[1])
        orb.setPalette(th)
        orb.setAvatar(if (persona() == "Yamin") null else avatarBitmap)
        refreshPills()
        styleButton(saveButton)
        sendBtn.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(th[0], th[2])
        ).apply { shape = GradientDrawable.OVAL }
    }

    private fun buildUi() {
        val match = LinearLayout.LayoutParams.MATCH_PARENT
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(30), dp(18), dp(30))
        }
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(c("#07040F"))
        }
        scrollView.addView(
            rootLayout,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(scrollView)

        // ওপরের অংশ: নাম ও সেটিংস বাটন
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = TextView(this).apply {
            text = "মাইশা ও ইয়ামিন"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        taglineView = TextView(this).apply {
            text = "✦  তোমার নিজের এআই বন্ধু  ✦"
            textSize = 12f
            letterSpacing = 0.1f
        }
        titleBox.addView(titleView)
        titleBox.addView(taglineView)
        val gear = TextView(this).apply {
            text = "⚙"
            textSize = 26f
            setTextColor(c("#CCFFFFFF"))
            setPadding(dp(12), dp(6), dp(4), dp(6))
        }
        header.addView(titleBox, LinearLayout.LayoutParams(0, wrap, 1f))
        header.addView(gear)
        rootLayout.addView(header)

        fun pillLp() = LinearLayout.LayoutParams(0, wrap, 1f).apply {
            setMargins(dp(4), 0, dp(4), 0)
        }

        // কে কথা বলবে
        pM = makePill("♀  মাইশা")
        pY = makePill("♂  ইয়ামিন")
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(pM, pillLp())
        row1.addView(pY, pillLp())
        rootLayout.addView(
            row1,
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(18) }
        )

        // ভাষা
        lBn = makePill("বাংলা")
        lHi = makePill("हिन्दी")
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(lBn, pillLp())
        row2.addView(lHi, pillLp())
        rootLayout.addView(
            row2,
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(8) }
        )

        pM.setOnClickListener {
            prefs.edit().putString("persona", "Maisha").apply()
            applyTtsLanguage()
            applyTheme()
            setStatus(idleText)
        }
        pY.setOnClickListener {
            prefs.edit().putString("persona", "Yamin").apply()
            applyTtsLanguage()
            applyTheme()
            setStatus(idleText)
        }
        lBn.setOnClickListener {
            prefs.edit().putString("lang", "bn").apply()
            refreshPills()
            if (!applyTtsLanguage()) {
                setStatus("ফোনে এই ভাষার ভয়েস নেই। Settings > Text-to-speech থেকে Google ভয়েস ডাউনলোড করুন।")
            } else {
                setStatus(idleText)
            }
        }
        lHi.setOnClickListener {
            prefs.edit().putString("lang", "hi").apply()
            refreshPills()
            if (!applyTtsLanguage()) {
                setStatus("ফোনে এই ভাষার ভয়েস নেই। Settings > Text-to-speech থেকে Google ভয়েস ডাউনলোড করুন।")
            } else {
                setStatus(idleText)
            }
        }

        // সেটিংস কার্ড (বয়স, key, মডেল)
        val settingsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(22)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = if (apiKey().isEmpty()) View.VISIBLE else View.GONE
        }
        val settingsTitle = TextView(this).apply {
            text = "⚙  সেটিংস"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        settingsCard.addView(settingsTitle)

        val ageInput = EditText(this).apply {
            hint = "বয়স (১৮ থেকে ৮০)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(age())
        }
        styleEdit(ageInput)
        val keyInput = EditText(this).apply {
            hint = "Gemini API key এখানে বসান"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(apiKey())
        }
        styleEdit(keyInput)
        val modelInput = EditText(this).apply {
            hint = "মডেলের নাম"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(model())
        }
        styleEdit(modelInput)
        val gap = { LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(8) } }
        settingsCard.addView(ageInput, gap())
        settingsCard.addView(keyInput, gap())
        settingsCard.addView(modelInput, gap())

        val voiceToggle = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        fun refreshVoiceToggle() {
            voiceToggle.text =
                if (prefs.getBoolean("cloud_voice", true)) "🔊 প্রাকৃতিক গলা: চালু (ইন্টারনেট লাগে)"
                else "🔈 প্রাকৃতিক গলা: বন্ধ (ফোনের গলা)"
            voiceToggle.background = glass(14)
        }
        refreshVoiceToggle()
        voiceToggle.setOnClickListener {
            prefs.edit().putBoolean("cloud_voice", !prefs.getBoolean("cloud_voice", true)).apply()
            cloudFails = 0
            refreshVoiceToggle()
        }
        settingsCard.addView(voiceToggle, gap())

        val helpText = TextView(this).apply {
            text = "ভলিউম বাটন দুবার চেপে চালু করতে: (১) অ্যাপের তথ্য খুলে ওপরে ডানের ⋮ চেপে \"Allow restricted settings\" দিন। (২) Accessibility-তে এই অ্যাপ চালু করুন। (৩) অন্য অ্যাপের ওপর দেখানোর অনুমতি দিন।"
            textSize = 13f
            setTextColor(c("#CCFFFFFF"))
        }
        settingsCard.addView(helpText, gap())

        val infoBtn = Button(this).apply { text = "১. অ্যাপের তথ্য খুলুন" }
        styleButton(infoBtn)
        infoBtn.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        settingsCard.addView(infoBtn, gap())
        val volBtn = Button(this).apply { text = "২. Accessibility খুলুন" }
        styleButton(volBtn)
        volBtn.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        settingsCard.addView(volBtn, gap())
        val overlayBtn = Button(this).apply { text = "৩. অন্য অ্যাপের ওপর দেখানোর অনুমতি" }
        styleButton(overlayBtn)
        overlayBtn.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        settingsCard.addView(overlayBtn, gap())

        val voiceBtn = Button(this).apply { text = "🔄 ফোনের গলা বদলান (একটা একটা করে শুনুন)" }
        styleButton(voiceBtn)
        voiceBtn.setOnClickListener { nextLocalVoice() }
        settingsCard.addView(voiceBtn, gap())

        saveButton = Button(this).apply { text = "সংরক্ষণ করুন" }
        saveButton.setOnClickListener {
            val a = normalizeDigits(ageInput.text.toString()).filter { it.isDigit() }.toIntOrNull()
            if (a == null || a < 18 || a > 80) {
                setStatus("বয়স ১৮ থেকে ৮০ এর মধ্যে দিন।")
            } else {
                prefs.edit()
                    .remove("good_model")
                    .putString("age", a.toString())
                    .putString("key", keyInput.text.toString().trim())
                    .putString(
                        "model",
                        modelInput.text.toString().trim().ifEmpty { "gemini-flash-latest" }
                    )
                    .apply()
                settingsCard.visibility = View.GONE
                setStatus("সংরক্ষণ হয়েছে। এখন মাঝের গোলকে দুবার ট্যাপ করে কথা বলুন।")
            }
        }
        settingsCard.addView(saveButton, gap())
        rootLayout.addView(
            settingsCard,
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(14) }
        )
        gear.setOnClickListener {
            settingsCard.visibility =
                if (settingsCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        // জাদুর গোলক
        orb = OrbView(this)
        rootLayout.addView(
            orb,
            LinearLayout.LayoutParams(match, dp(340)).apply { topMargin = dp(8) }
        )
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleConversation()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!conversation) setStatus(idleText)
                return true
            }
        })
        orb.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            true
        }

        statusView = TextView(this).apply {
            text = idleText
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(c("#E6FFFFFF"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        rootLayout.addView(statusView)

        // কথার বাবল
        chatBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rootLayout.addView(
            chatBox,
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10) }
        )

        // লিখে প্রশ্ন করার ঘর
        typeInput = EditText(this).apply {
            hint = "অথবা এখানে লিখে বলো..."
            inputType = InputType.TYPE_CLASS_TEXT
        }
        styleEdit(typeInput)
        sendBtn = TextView(this).apply {
            text = "➤"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        sendBtn.setOnClickListener {
            val t = typeInput.text.toString().trim()
            if (t.isNotEmpty() && !busy) {
                typeInput.setText("")
                ask(t)
            }
        }
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inputRow.addView(typeInput, LinearLayout.LayoutParams(0, wrap, 1f))
        inputRow.addView(
            sendBtn,
            LinearLayout.LayoutParams(dp(50), dp(50)).apply { leftMargin = dp(10) }
        )
        rootLayout.addView(
            inputRow,
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(12) }
        )

        applyTheme()
    }

    private fun addBubble(text: String, fromUser: Boolean) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = dp(290)
            background = if (fromUser) accentBg(18) else glass(18)
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(8)
            gravity = if (fromUser) Gravity.END else Gravity.START
        }
        chatBox.addView(tv, lp)
        if (chatBox.childCount > 30) chatBox.removeViewAt(0)
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setStatus(s: String) {
        statusView.text = s
    }

    private fun appendLog(s: String) {
        if (s.startsWith("আপনি: ")) {
            addBubble(s.removePrefix("আপনি: "), true)
        } else {
            val i = s.indexOf(": ")
            addBubble(if (i >= 0) s.substring(i + 2) else s, false)
        }
    }

    // ---------- টানা কথোপকথন ----------

    private fun toggleConversation() {
        if (conversation) {
            stopConversation("বন্ধ করলাম। আবার চালু করতে দুবার ট্যাপ করুন।")
        } else {
            startConversation()
        }
    }

    private fun startConversation() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("এই ফোনে ভয়েস শোনার সার্ভিস পাওয়া যায়নি। Google অ্যাপ আপডেট করুন, অথবা লিখে প্রশ্ন করুন।")
            return
        }
        conversation = true
        errorCount = 0
        beginCall()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startListening()
    }

    private fun stopConversation(msg: String) {
        conversation = false
        endCall()
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        speakId++
        stopAudio()
        tts?.stop()
        busy = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        orb.mode = OrbView.Mode.IDLE
        setStatus(msg)
    }

    private fun afterSpeech() {
        if (conversation) {
            handler.postDelayed({
                if (conversation && !busy) startListening()
            }, 500)
        } else {
            orb.mode = OrbView.Mode.IDLE
            setStatus(idleText)
        }
    }

    private fun isStopCommand(t: String): Boolean {
        val words = t.split(Regex("[\\s,.!?।]+")).filter { it.isNotEmpty() }
        val padded = " " + words.joinToString(" ") + " "
        return listOf(
            "থামো", "থামুন", "কথা বন্ধ করো", "বাই", "bye", "stop", "চুপ করো",
            "रुको", "चुप करो", "बात बंद करो", "अलविदा"
        ).any { padded.contains(" $it ") }
    }

    // ---------- কথা শোনা ----------

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            orb.pushLevel(rmsdB)
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            busy = false
            if (!conversation) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                stopConversation("মাইক্রোফোনের অনুমতি দিন।")
                return
            }
            if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) {
                errorCount = 0
                listenAgain(400)
                return
            }
            errorCount++
            if (errorCount > 20) {
                stopConversation("শোনা যাচ্ছে না (কোড $error)। আবার চালু করুন।")
            } else {
                setStatus("আবার সংযোগ করছি...")
                listenAgain(2000)
            }
        }

        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (text.isNullOrBlank()) {
                busy = false
                listenAgain(400)
            } else {
                errorCount = 0
                ask(text)
            }
        }
    }

    private fun startListening() {
        if (busy) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        speakId++
        stopAudio()
        tts?.stop()
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(listener)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (lang() == "hi") "hi-IN" else "bn-BD")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
        }
        busy = true
        setStatus("শুনছি... বলুন")
        orb.mode = OrbView.Mode.LISTENING
        recognizer?.startListening(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                setStatus("অনুমতি পেয়েছি। এবার আবার দুবার ট্যাপ করুন।")
            } else {
                setStatus("মাইক্রোফোনের অনুমতি ছাড়া শুনতে পারব না। লিখে প্রশ্ন করতে পারেন।")
            }
        }
    }

    // ---------- ফোনের কমান্ড (টর্চ, ব্যাটারি, অ্যাপ খোলা) ----------

    private fun hasAny(t: String, words: List<String>): Boolean = words.any { t.contains(it) }

    private fun setTorch(on: Boolean): Boolean {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { cid ->
                val ch = cm.getCameraCharacteristics(cid)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return false
            cm.setTorchMode(id, on)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun batteryReply(): String {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val st = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING
        return if (lang() == "hi") {
            "बैटरी अभी $p प्रतिशत है" + (if (charging) " और चार्ज हो रही है।" else "।")
        } else {
            "ব্যাটারি এখন $p শতাংশ আছে" + (if (charging) " আর চার্জ হচ্ছে।" else "।")
        }
    }

    private val appAliases: List<Pair<List<String>, String>> = listOf(
        listOf("ইউটিউব", "youtube", "यूट्यूब") to "youtube",
        listOf("ফেসবুক", "facebook", "फेसबुक") to "facebook",
        listOf("মেসেঞ্জার", "ম্যাসেঞ্জার", "messenger", "मैसेंजर") to "messenger",
        listOf("হোয়াটসঅ্যাপ", "whatsapp", "व्हाट्सएप", "वॉट्सऐप") to "whatsapp",
        listOf("ক্রোম", "chrome", "क्रोम") to "chrome",
        listOf("গুগল", "google", "गूगल") to "google",
        listOf("ক্যামেরা", "camera", "कैमरा") to "camera",
        listOf("ক্যালকুলেটর", "calculator", "कैलकुलेटर") to "calculator",
        listOf("সেটিংস", "সেটিং", "settings", "सेटिंग") to "settings",
        listOf("গ্যালারি", "gallery", "गैलरी") to "gallery",
        listOf("ইনস্টাগ্রাম", "instagram", "इंस्टाग्राम") to "instagram",
        listOf("টেলিগ্রাম", "telegram", "टेलीग्राम") to "telegram",
        listOf("জিমেইল", "gmail", "जीमेल") to "gmail",
        listOf("ম্যাপ", "maps", "मैप") to "maps",
        listOf("টিকটক", "tiktok") to "tiktok",
        listOf("ইমো", "imo") to "imo",
        listOf("বিকাশ", "bkash") to "bkash",
        listOf("নগদ", "nagad") to "nagad"
    )

    private fun openApp(t: String): String? {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        var chosen: ResolveInfo? = null

        for ((keys, target) in appAliases) {
            if (keys.any { t.contains(it) }) {
                chosen = apps.firstOrNull {
                    it.loadLabel(pm).toString().lowercase(Locale.ROOT).contains(target)
                }
                if (chosen != null) break
            }
        }
        if (chosen == null) {
            chosen = apps.firstOrNull {
                val l = it.loadLabel(pm).toString().lowercase(Locale.ROOT)
                l.length >= 3 && t.contains(l)
            }
        }
        val app = chosen ?: return null
        val label = app.loadLabel(pm).toString()
        return try {
            val i = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(app.activityInfo.packageName, app.activityInfo.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            if (lang() == "hi") "$label खुल रहा है।" else "$label খুলছি।"
        } catch (e: Exception) {
            null
        }
    }

    private fun handleLocalCommand(raw: String): String? {
        val t = raw.lowercase(Locale.ROOT)
        val hi = lang() == "hi"

        // টর্চ
        if (hasAny(t, listOf("টর্চ", "torch", "flashlight", "flash light", "टॉर्च", "टार्च", "फ्लैशलाइट"))) {
            val off = hasAny(t, listOf("নিভ", "বন্ধ", "অফ", "off", "बंद", "बुझ", "ऑफ"))
            val on = hasAny(t, listOf("জ্বাল", "জ্বেল", "চালু", "অন", "on", "जला", "चालू", "ऑन"))
            if (on != off) {
                val ok = setTorch(on)
                return if (!ok) {
                    if (hi) "इस फोन पर टॉर्च नहीं चल सका।" else "এই ফোনে টর্চ চালাতে পারলাম না।"
                } else if (on) {
                    if (hi) "टॉर्च जला दी।" else "টর্চ জ্বালিয়ে দিলাম।"
                } else {
                    if (hi) "टॉर्च बंद कर दी।" else "টর্চ নিভিয়ে দিলাম।"
                }
            }
        }

        // ব্যাটারি
        if (hasAny(t, listOf("ব্যাটারি", "battery", "बैटरी")) ||
            (hasAny(t, listOf("চার্জ", "चार्ज")) && hasAny(t, listOf("কত", "कितना")))
        ) {
            return batteryReply()
        }

        // অ্যাপ খোলা
        if (hasAny(t, listOf("খোল", "ওপেন", "open", "खोल", "ओपन", "चला"))) {
            val r = openApp(t)
            if (r != null) return r
        }
        return null
    }

    // ---------- কল ও গান ----------

    private var pendingCall: Pair<String, String>? = null
    private var waitingSong = false
    private var choices: List<Pair<String, String>> = emptyList()

    private fun askChoice(list: List<Pair<String, String>>) {
        choices = list.take(5)
        val numbers = listOf("এক", "দুই", "তিন", "চার", "পাঁচ")
        val lines = choices.mapIndexed { i, c ->
            "${numbers[i]}: ${c.first}, শেষে ${c.second.filter { it.isDigit() }.takeLast(4)}"
        }
        say("কোনটায় কল করব? " + lines.joinToString("। ") + "। নম্বর বলুন, অথবা বাতিল বলুন।")
    }

    private fun choiceIndex(words: List<String>): Int {
        val options = listOf(
            listOf("এক", "১", "1", "one", "প্রথম", "প্রথমটা", "पहला", "एक"),
            listOf("দুই", "২", "2", "two", "to", "দ্বিতীয়", "দ্বিতীয়টা", "दो", "दूसरा"),
            listOf("তিন", "৩", "3", "three", "তৃতীয়", "তৃতীয়টা", "तीन"),
            listOf("চার", "৪", "4", "four", "चार"),
            listOf("পাঁচ", "৫", "5", "five", "पांच")
        )
        return options.indexOfFirst { o -> words.any { it in o || it.removeSuffix("টা") in o } }
    }

    private val callRegex = Regex(
        "^(.+?)\\s*(?:কে|को)?\\s+(?:একটা\\s+|একটু\\s+)?(?:কল|ফোন|कॉल|फोन)\\s*" +
            "(?:করো|কর|করুন|করেন|দাও|দে|দেন|লাগাও|करो|कर|लगाओ)(?:\\s+(?:তো|না))?$"
    )

    // "কল জয়", "কল করো মেহেদী কে", "call joy"
    private val callFirstRegex = Regex(
        "^(?:(?:কল|call|कॉल)(?:\\s+(?:করো|কর|করুন|দাও|দে|to|करो))?|" +
            "(?:ফোন|फोन)\\s+(?:করো|কর|করুন|দাও|দে|करो))\\s+(\\S+(?:\\s+\\S+){0,2})$"
    )

    private fun say(msg: String) {
        appendLog("${displayName()}: $msg")
        busy = false
        speak(msg)
    }

    private fun handleAction(raw: String): Boolean {
        val t = raw.lowercase(Locale.ROOT).replace(Regex("[।.!?,]"), " ").trim()
        val words = t.split(Regex("\\s+"))

        pendingCall?.let { (name, number) ->
            pendingCall = null
            if (words.any { it in listOf("হ্যাঁ", "হা", "হুম", "জি", "yes", "हाँ", "हां") }) {
                placeCall(name, number)
                return true
            }
            if (words.any { it in listOf("না", "no", "नहीं") }) {
                say("ঠিক আছে, কল করছি না।")
                return true
            }
        }
        if (choices.isNotEmpty()) {
            val list = choices
            val i = choiceIndex(words)
            if (i in list.indices) {
                choices = emptyList()
                placeCall(list[i].first, list[i].second)
                return true
            }
            choices = emptyList()
            if (words.any { it in listOf("বাতিল", "না", "cancel", "नहीं") }) {
                say("ঠিক আছে, কল করছি না।")
                return true
            }
        }
        if (waitingSong) {
            waitingSong = false
            playSong(raw)
            return true
        }

        // "লাস্টে ৫০৯ নাম্বার" অংশটা আলাদা করা
        val digitWords = listOf("শূন্য", "এক", "দুই", "তিন", "চার", "পাঁচ", "ছয়", "সাত", "আট", "নয়")
        var spoken = normalizeDigits(t)
        digitWords.forEachIndexed { i, w ->
            spoken = spoken.replace(Regex("(?<=^|\\s)$w(?=\\s|$)"), i.toString())
        }
        val tail = Regex(
            "(?:লাস্টে|লাস্ট|লাষ্টে|শেষে|শেষের|last)\\s*(?:এ\\s+)?([0-9][0-9 ]*)" +
                "(?:\\s*(?:নাম্বার|নম্বর|number))?(?:\\s*(?:আছে|ওয়ালা))?"
        ).find(spoken)
        val suffix = tail?.groupValues?.get(1)?.filter { it.isDigit() } ?: ""
        val command = if (tail == null) t
            else spoken.removeRange(tail.range).replace(Regex("\\s+"), " ").trim()

        (callRegex.find(command) ?: callFirstRegex.find(command))?.let {
            val who = it.groupValues[1].trim().removeSuffix("কে").trim()
            if (who in listOf("তুমি", "আপনি", "আমাকে", "একটা", "একটু", "করো", "কর", "করুন", "দাও", "দে")) {
                say("কাকে কল করব? যেমন বলুন, জয় কে কল করো।")
            } else {
                startCallByName(who, suffix)
            }
            return true
        }

        if (wantsNews(t)) {
            readNews(raw)
            return true
        }

        val wantsSong = hasAny(t, listOf("গান", "song", "गाना")) &&
            hasAny(t, listOf("প্লে", "চালা", "বাজা", "শোনা", "play", "चला", "बजा", "सुना"))
        if (wantsSong) {
            val filler = setOf(
                "একটি", "একটা", "গান", "গানটি", "গানটা", "প্লে", "করো", "কর", "করুন", "দাও", "চালাও",
                "বাজাও", "শোনাও", "আমাকে", "তো", "play", "a", "song", "एक", "गाना", "चलाओ", "बजाओ", "सुनाओ"
            )
            val name = words.filter { it !in filler }.joinToString(" ")
            if (name.isBlank()) {
                waitingSong = true
                say("কোন গান শুনবেন? নাম বলুন।")
            } else {
                playSong(name)
            }
            return true
        }
        return false
    }

    private fun wantsNews(t: String): Boolean {
        if (hasAny(t, listOf("তোমার", "আপনার", "तुम्हार", "आपक"))) return false
        val news = hasAny(t, listOf("খবর", "সংবাদ", "নিউজ", "news", "खबर", "समाचार"))
        val place = hasAny(t, listOf("দেশ", "বিশ্ব", "দুনিয়া", "देश", "दुनिया"))
        val ask = hasAny(t, listOf("আজ", "শোনাও", "শোনান", "বলো", "আজকে", "आज", "सुनाओ", "बताओ", "today"))
        val state = hasAny(t, listOf("অবস্থা", "পরিস্থিতি", "हाल", "हालात", "स्थिति"))
        return (news && (place || ask)) || (place && state)
    }

    private fun headlines(url: String, count: Int): List<String> {
        val con = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        con.connectTimeout = 8000
        con.readTimeout = 8000
        val out = ArrayList<String>()
        try {
            con.inputStream.use { input ->
                val x = android.util.Xml.newPullParser()
                x.setInput(input, null)
                var inItem = false
                while (out.size < count && x.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (x.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                    if (x.name == "item") inItem = true
                    else if (inItem && x.name == "title") {
                        out.add(x.nextText().trim())
                        inItem = false
                    }
                }
            }
        } finally {
            con.disconnect()
        }
        return out
    }

    private fun readNews(userText: String) {
        val hindi = userText.any { it in '\u0900'..'\u097F' && it != '।' }
        val region = if (hindi) "hl=hi&gl=IN&ceid=IN:hi" else "hl=bn&gl=BD&ceid=BD:bn"
        val base = "https://news.google.com/rss"
        val crypto = Uri.encode(if (hindi) "क्रिप्टो when:3d" else "ক্রিপ্টো when:3d")
        val inCall = conversation
        busy = true
        setStatus("আজকের খবর আনছি...")
        orb.mode = OrbView.Mode.THINKING
        Thread {
            val all = ArrayList<String>()
            listOf(
                "$base?$region" to 3,
                "$base/headlines/section/topic/WORLD?$region" to 3,
                "$base/search?q=$crypto&$region" to 1
            ).forEach { (url, count) ->
                try {
                    headlines(url, count).forEach { if (it !in all) all.add(it) }
                } catch (e: Exception) {
                    // একটা উৎস না এলে বাকিগুলো পড়া হবে
                }
            }
            runOnUiThread {
                busy = false
                if (inCall && !conversation) return@runOnUiThread
                if (all.isEmpty()) {
                    say("খবর আনতে পারলাম না। ইন্টারনেট চেক করুন।")
                    return@runOnUiThread
                }
                val body = all.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("।\n")
                val msg = "আজকের গুরুত্বপূর্ণ খবর।\n$body"
                history.add("user" to userText)
                history.add("model" to msg)
                appendLog("${displayName()}: $msg")
                speakLocal(msg)
            }
        }.start()
    }

    private fun playSong(name: String) {
        val search = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .putExtra(SearchManager.QUERY, name)
            .setPackage("com.google.android.apps.youtube.music")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(name))
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            try {
                startActivity(search)
            } catch (e: ActivityNotFoundException) {
                startActivity(fallback)
            }
            busy = false
            // গানের আওয়াজ মাইকে না ঢোকে, তাই শোনা বন্ধ
            stopConversation("$name চালাচ্ছি। আবার কথা বলতে ভলিউম দুবার চাপুন।")
        } catch (e: Exception) {
            say("গানটা চালাতে পারলাম না।")
        }
    }

    // বাংলা ও ইংরেজি নামকে উচ্চারণের ব্যঞ্জনবর্ণ দিয়ে মেলানো (জয় = Joy)
    private fun soundKey(name: String): String {
        val bn = mapOf(
            "কখ" to "k", "গঘ" to "g", "ঙংঞণন" to "n", "চছ" to "c", "জঝয" to "j", "টঠতথৎ" to "t",
            "ডঢদধ" to "d", "পফ" to "p", "বভ" to "b", "ম" to "m", "রড়ঢ়" to "r", "ল" to "l",
            "শষস" to "s", "হ" to "h", "য়" to "y"
        )
        var x = java.text.Normalizer.normalize(name.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        x = x.replace("\u09af\u09bc", "y").replace("\u09a1\u09bc", "r").replace("\u09a2\u09bc", "r")
        x = x.replace("ch", "c").replace("sh", "s").replace("ph", "p").replace("f", "p")
            .replace("z", "j").replace("q", "k").replace("v", "b")
            .replace(Regex("([bdgjkt])h"), "$1")
        val out = StringBuilder()
        for (ch in x) {
            val m = bn.entries.firstOrNull { it.key.contains(ch) }?.value
            if (m != null) out.append(m)
            else if (ch in 'a'..'z' && ch !in "aeiouw") out.append(ch)
        }
        return out.toString().replace(Regex("(.)\\1+"), "$1")
    }

    private fun startCallByName(name: String, suffix: String) {
        val need = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        if (need.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(need, 3)
            busy = false
            stopConversation("কন্টাক্ট ও ফোনের অনুমতি দিন, তারপর আবার বলুন।")
            return
        }
        val all = ArrayList<Pair<String, String>>()
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        contentResolver.query(
            phone,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )?.use { cur ->
            while (cur.moveToNext()) {
                val n = cur.getString(0) ?: continue
                val num = cur.getString(1) ?: continue
                all.add(n to num)
            }
        }
        fun unique(l: List<Pair<String, String>>) =
            l.distinctBy { it.first + it.second.filter { c -> c.isDigit() }.takeLast(10) }

        val key = soundKey(name)
        if (suffix.isNotEmpty()) {
            all.retainAll { normalizeDigits(it.second).filter { c -> c.isDigit() }.endsWith(suffix) }
        }
        val match = all.firstOrNull { it.first.trim().equals(name, ignoreCase = true) }
            ?: all.firstOrNull {
                key.isNotEmpty() && (soundKey(it.first) == key ||
                    it.first.split(" ").any { w -> soundKey(w) == key })
            }
        if (match == null) say(
            if (suffix.isEmpty()) "$name নামে কাউকে কন্টাক্টে পেলাম না।"
            else "$name নামে শেষে $suffix আছে এমন নম্বর পেলাম না।"
        )
        else placeCall(match.first, match.second)
    }

    private fun placeCall(name: String, number: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            busy = false
            stopConversation("$name-কে কল করছি।")
        } catch (e: Exception) {
            say("কল করতে পারলাম না।")
        }
    }

    // ---------- এআই-কে জিজ্ঞেস করা ----------

    private fun systemPrompt(): String {
        val name = if (persona() == "Yamin") "Yamin" else "Maisha"
        val gender = if (persona() == "Yamin") "boy/man" else "girl/woman"
        val langName = if (lang() == "hi") "Hindi (Devanagari script)" else "Bangla (Bengali script)"
        return "You are $name, a ${age()}-year-old $gender, and the user's very close, warm, " +
            "playful, platonic friend. Talk exactly like a real friend of that age would. " +
            "Always reply only in $langName. Use correct grammar for a $gender speaker " +
            "(this matters in Hindi). Your reply is read aloud, so keep it short " +
            "(at most 2 short sentences unless the user asks for more), with no markdown, no lists " +
            "and no emojis. When the user says something right or wrong, tell them kindly " +
            "and explain why. The app itself handles torch on/off, battery level and opening apps " +
            "without you. If the user asks to open an app and you are the one answering, " +
            "say you could not find that app. The app also handles calling contacts and playing songs itself. Messages are not supported yet, so " +
            "if asked, say honestly that this feature is coming soon. " +
            "Never pretend you did something you did not do."
    }

    private fun ask(userText: String) {
        appendLog("আপনি: $userText")
        val name = displayName()
        val t = userText.lowercase(Locale.ROOT)

        // থামার কথা বললে কথোপকথন বন্ধ
        if (isStopCommand(t)) {
            val bye = if (lang() == "hi") "ठीक है, फिर बात करते हैं।" else "ঠিক আছে, পরে কথা হবে।"
            appendLog("$name: $bye")
            conversation = false
            endCall()
            busy = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            orb.mode = OrbView.Mode.IDLE
            speak(bye)
            return
        }

        if (handleAction(userText)) return

        val local = handleLocalCommand(userText)
        if (local != null) {
            appendLog("$name: $local")
            busy = false
            speak(local)
            return
        }
        val key = apiKey()
        if (key.isEmpty()) {
            busy = false
            stopConversation("আগে ওপরের সেটিংসে (⚙) Gemini API key বসিয়ে সংরক্ষণ করুন।")
            return
        }
        busy = true
        setStatus("ভাবছি...")
        orb.mode = OrbView.Mode.THINKING
        val inCall = conversation
        Thread {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val reply = callWithFallback(userText, key)
                val secs = (SystemClock.elapsedRealtime() - t0) / 100 / 10.0
                lastInfo = "$lastModelUsed · ${secs}s"
                runOnUiThread {
                    if (inCall && !conversation) return@runOnUiThread
                    history.add("user" to userText)
                    history.add("model" to reply)
                    appendLog("$name: $reply")
                    busy = false
                    speak(reply)
                }
            } catch (e: IOException) {
                runOnUiThread {
                    busy = false
                    setStatus("ইন্টারনেট সংযোগ চেক করুন।")
                    orb.mode = OrbView.Mode.IDLE
                    listenAgain(3000)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false
                    setStatus(e.message ?: "কিছু একটা সমস্যা হয়েছে।")
                    orb.mode = OrbView.Mode.IDLE
                    listenAgain(3000)
                }
            }
        }.start()
    }

    private class ApiError(val code: Int, message: String) : Exception(message)

    private var lastModelUsed = ""

    // সার্ভার ব্যস্ত বা মডেল না পেলে নিজে থেকে অন্য মডেলে চেষ্টা করে
    private fun callWithFallback(userText: String, key: String): String {
        val candidates = ArrayList<String>()
        fun add(m: String) {
            val n = m.removePrefix("models/").trim()
            if (n.isNotEmpty() && n !in candidates) candidates.add(n)
        }
        val good = prefs.getString("good_model", "") ?: ""
        if (good.isNotBlank()) {
            add(good)
        } else {
            for (m in listFlashModels(key)) add(m)
        }
        add(model())
        var fetched = good.isBlank()
        var i = 0
        var lastErr: Exception? = null
        while (i < candidates.size && i < 8) {
            val m = candidates[i]
            try {
                val r = try {
                    callGemini(userText, key, m, true)
                } catch (e: ApiError) {
                    if (e.code == 400) callGemini(userText, key, m, false) else throw e
                }
                prefs.edit().putString("good_model", m).apply()
                lastModelUsed = m
                return r
            } catch (e: ApiError) {
                lastErr = e
                if (e.code == 400 || e.code == 401 || e.code == 403) throw e
            }
            i++
            if (i >= candidates.size && !fetched) {
                fetched = true
                for (m2 in listFlashModels(key)) add(m2)
            }
        }
        throw lastErr ?: Exception("কোনো মডেল সাড়া দেয়নি।")
    }

    private fun fetchModelNames(key: String): List<String> {
        return try {
            val conn = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
                .openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 10000
                conn.setRequestProperty("x-goog-api-key", key)
                if (conn.responseCode !in 200..299) return emptyList()
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONObject(raw).optJSONArray("models") ?: return emptyList()
                val out = ArrayList<String>()
                for (k in 0 until arr.length()) {
                    val o = arr.getJSONObject(k)
                    val methods = o.optJSONArray("supportedGenerationMethods") ?: continue
                    var ok = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") ok = true
                    }
                    if (ok) out.add(o.optString("name").removePrefix("models/"))
                }
                out
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // দ্রুত (lite) মডেল আগে
    private fun listFlashModels(key: String): List<String> {
        val bad = listOf(
            "image", "tts", "live", "audio", "robotics", "computer",
            "thinking", "vision", "embedding", "aqa", "learnlm", "gemma"
        )
        val names = fetchModelNames(key).filter { n ->
            n.contains("flash") && bad.none { n.contains(it) }
        }
        val order = compareBy<String> { !it.contains("lite") }.thenByDescending { it }
        val stable = names.filter { !it.contains("preview") && !it.contains("exp") }.sortedWith(order)
        val unstable = names.filter { it.contains("preview") || it.contains("exp") }.sortedWith(order)
        return stable + unstable
    }

    private fun ttsModels(key: String): List<String> {
        ttsModelCache?.let { return it }
        val found = fetchModelNames(key).filter { it.contains("tts") }
            .sortedWith(
                compareBy<String> { it.contains("lite") }
                    .thenBy { it.contains("preview") }
                    .thenByDescending { it }
            )
        if (found.isNotEmpty()) ttsModelCache = found
        return if (found.isEmpty()) listOf("gemini-2.5-flash-preview-tts") else found
    }

    private fun voicesFor(): List<String> =
        if (persona() == "Yamin") listOf("Puck", "Charon", "Orus")
        else listOf("Leda", "Kore", "Zephyr", "Aoede")

    private enum class TtsResult { OK, QUOTA, BAD, RETRY }

    private var ttsQuotaHit = false
    private var ttsDebug = ""

    // ইমোজি, তারকা-চিহ্ন ইত্যাদি বাদ, নইলে গলা অদ্ভুত শব্দ করে
    private fun cleanForSpeech(t: String): String {
        var x = t.replace(Regex("[*_#`~>|\\[\\]{}<]"), " ")
        x = x.replace("…", "।").replace("...", "।")
        x = x.replace(Regex("[\\p{So}\\p{Cs}\\uFE0F\\u200D]"), "")
        return x.replace(Regex("\\s+"), " ").trim()
    }

    private fun ttsAttempt(
        m: String,
        v: String,
        text: String,
        key: String,
        out: Array<Pair<ByteArray, Int>?>,
        timeoutMs: Int
    ): TtsResult {
        return try {
            val body = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", text))
                        )
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", v)
                                )
                            )
                        )
                )
            val conn = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/" +
                    m + ":generateContent"
            ).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = timeoutMs
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == 429) {
                    ttsDebug = "সীমা শেষ (429)"
                    return TtsResult.QUOTA
                }
                if (code in 400..404) {
                    ttsDebug = "$m, $v: কোড $code"
                    return TtsResult.BAD
                }
                if (code !in 200..299) {
                    ttsDebug = "$m: কোড $code"
                    return TtsResult.RETRY
                }
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val inline = JSONObject(raw)
                    .optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                    ?.optJSONObject(0)?.optJSONObject("inlineData") ?: return TtsResult.RETRY
                val data = inline.optString("data")
                if (data.isEmpty()) return TtsResult.RETRY
                val rate = Regex("rate=(\\d+)").find(inline.optString("mimeType"))
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                out[0] = Pair(Base64.decode(data, Base64.DEFAULT), rate)
                TtsResult.OK
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            ttsDebug = "$m: " + (if (e is java.net.SocketTimeoutException) "সময় শেষ" else e.javaClass.simpleName)
            TtsResult.RETRY
        }
    }

    // Gemini-র প্রাকৃতিক গলা। গলা (ভয়েস) একবার ঠিক হলে আর বদলায় না।
    private fun fetchTts(rawText: String, key: String, deadline: Long): Pair<ByteArray, Int>? {
        val text = cleanForSpeech(rawText)
        if (text.isEmpty()) return null
        val out = arrayOfNulls<Pair<ByteArray, Int>>(1)
        val saved = prefs.getString("good_tts_" + persona(), "") ?: ""
        var savedModel = ""
        var savedVoice = ""
        if (saved.contains("|")) {
            savedModel = saved.substringBefore("|")
            savedVoice = saved.substringAfter("|")
        }
        val models = ArrayList<String>()
        if (savedModel.isNotEmpty()) models.add(savedModel)
        for (m in ttsModels(key).take(2)) if (m !in models) models.add(m)
        val voices = ArrayList<String>()
        if (savedVoice.isNotEmpty()) voices.add(savedVoice)
        for (v in voicesFor()) if (v !in voices) voices.add(v)

        for (v in voices.take(3)) {
            var allBad = true
            for (m in models.take(3)) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left < 1500) return null
                when (ttsAttempt(m, v, text, key, out, left.toInt().coerceAtMost(12000))) {
                    TtsResult.OK -> {
                        prefs.edit().putString("good_tts_" + persona(), "$m|$v").apply()
                        return out[0]
                    }
                    TtsResult.QUOTA -> {
                        ttsQuotaHit = true
                        return null
                    }
                    TtsResult.BAD -> {}
                    TtsResult.RETRY -> allBad = false
                }
            }
            // সাময়িক সমস্যা হলে গলা বদলাই না, শুধু ভুল গলার নাম হলে পরেরটা দেখি
            if (!allBad) break
        }
        return null
    }

    // আওয়াজের শুরু-শেষে ছোট নীরবতা ও মসৃণ ফেড, যাতে "খট"/"ছ্যাঁচ" শব্দ না হয়
    private fun polishPcm(pcm: ByteArray, rate: Int): ByteArray {
        val n = pcm.size / 2
        if (n < 2) return pcm
        val lead = rate * 80 / 1000
        val tail = rate * 150 / 1000
        val out = ByteArray((lead + n + tail) * 2)
        val fadeIn = (rate * 8 / 1000).coerceAtLeast(1)
        val fadeOut = (rate * 25 / 1000).coerceAtLeast(1)
        for (i in 0 until n) {
            var v = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
            var g = 1.0
            if (i < fadeIn) g = i.toDouble() / fadeIn
            if (n - 1 - i < fadeOut) g = minOf(g, (n - 1 - i).toDouble() / fadeOut)
            v = (v * g).toInt()
            val o = (lead + i) * 2
            out[o] = (v and 0xFF).toByte()
            out[o + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun stopAudio() {
        val t = audioTrack
        audioTrack = null
        if (t != null) {
            try {
                t.stop()
            } catch (e: Exception) {
            }
            t.release()
        }
    }

    private fun playPcm(raw: ByteArray, rate: Int) {
        stopAudio()
        val pcm = polishPcm(raw, rate)
        val frames = pcm.size / 2
        if (frames < 2) {
            afterSpeech()
            return
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.setNotificationMarkerPosition((frames - 1).coerceAtLeast(1))
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(t: AudioTrack?) {
                runOnUiThread {
                    if (audioTrack === track) {
                        stopAudio()
                        afterSpeech()
                    }
                }
            }

            override fun onPeriodicNotification(t: AudioTrack?) {}
        })
        audioTrack = track
        track.play()
        val durMs = frames * 1000L / rate
        handler.postDelayed({
            if (audioTrack === track) {
                stopAudio()
                afterSpeech()
            }
        }, durMs + 800)
    }

    private fun callGemini(userText: String, key: String, modelName: String, noThink: Boolean): String {
        val contents = JSONArray()
        for ((role, text) in history.takeLast(30)) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userText)))
        )
        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt()))
                )
            )
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject().put("maxOutputTokens", 400).put("temperature", 0.8).apply {
                    if (noThink) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            )

        val url = URL(
            "https://generativelanguage.googleapis.com/v1beta/models/" +
                modelName + ":generateContent"
        )
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 40000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", key)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() } ?: ""

            if (code !in 200..299) {
                throw ApiError(
                    code,
                    when (code) {
                        429 -> "অনেক বেশি প্রশ্ন হয়ে গেছে। এক মিনিট পরে চেষ্টা করুন।"
                        400, 401, 403 -> "API key বা মডেলের নাম ঠিক আছে কি দেখুন (কোড $code)।"
                        404 -> "মডেলের নাম পাওয়া যায়নি। মডেল ঘরে অন্য নাম দিন (কোড 404)।"
                        else -> "সার্ভারে সমস্যা (কোড $code)।"
                    }
                )
            }

            val parts = JSONObject(raw)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.optBoolean("thought", false)) continue
                    sb.append(p.optString("text", ""))
                }
            }
            val reply = sb.toString().trim()
            if (reply.isEmpty()) throw ApiError(204, "এআই কোনো উত্তর দেয়নি, আবার চেষ্টা করুন।")
            return reply
        } finally {
            conn.disconnect()
        }
    }

    // ---------- কথা বলা ----------

    private fun localeFor(): Locale =
        if (lang() == "hi") Locale("hi", "IN") else Locale("bn", "BD")

    private fun applyTtsLanguage(): Boolean {
        val t = tts ?: return false
        if (!ttsReady) return false
        val r = t.setLanguage(localeFor())
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            return false
        }
        val saved = prefs.getString("local_voice_" + lang(), null)
        if (saved != null) {
            val v = t.voices?.firstOrNull { it.name == saved }
            if (v != null) t.setVoice(v)
        }
        t.setPitch(if (persona() == "Yamin") 0.8f else 1.2f)
        t.setSpeechRate(1.0f)
        return true
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    runOnUiThread { afterSpeech() }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread { afterSpeech() }
                }
            })
            if (!applyTtsLanguage()) {
                setStatus("ফোনে এই ভাষার ভয়েস নেই। Settings > Text-to-speech থেকে Google ভয়েস ডাউনলোড করুন।")
            }
        } else {
            setStatus("ফোনের বলার ইঞ্জিন চালু হয়নি।")
        }
    }

    private fun speak(text: String) {
        val key = apiKey()
        if (key.isNotEmpty() && prefs.getBoolean("cloud_voice", true)) {
            val myId = ++speakId
            setStatus(if (lastInfo.isNotEmpty()) "গলা তৈরি করছি... ($lastInfo)" else "গলা তৈরি করছি...")
            orb.mode = OrbView.Mode.THINKING
            Thread {
                ttsQuotaHit = false
                ttsDebug = ""
                val deadline = SystemClock.elapsedRealtime() + 14000
                var res = try {
                    fetchTts(text, key, deadline)
                } catch (e: Exception) {
                    null
                }
                if (res == null && !ttsQuotaHit && deadline - SystemClock.elapsedRealtime() > 4000) {
                    res = try {
                        fetchTts(text, key, deadline)
                    } catch (e: Exception) {
                        null
                    }
                }
                val finalRes = res
                val quota = ttsQuotaHit
                val dbg = ttsDebug
                runOnUiThread {
                    if (myId != speakId) return@runOnUiThread
                    if (finalRes != null) {
                        cloudFails = 0
                        setStatus("বলছি...")
                        orb.mode = OrbView.Mode.SPEAKING
                        playPcm(finalRes.first, finalRes.second)
                    } else {
                        cloudFails++
                        orb.mode = OrbView.Mode.IDLE
                        afterSpeech()
                        setStatus(
                            if (quota) "আজকের ফ্রি গলার সীমা শেষ। উত্তর নিচে লেখা আছে।"
                            else "গলা পাওয়া যায়নি ($dbg)। উত্তর নিচে লেখা আছে।"
                        )
                    }
                }
            }.start()
        } else {
            speakLocal(text)
        }
    }

    // ফোনে থাকা গলাগুলো একে একে বদলে শুনিয়ে দেখায়, পছন্দেরটা মনে রাখে
    private fun nextLocalVoice() {
        val t = tts
        if (t == null || !ttsReady) {
            setStatus("ফোনের বলার ইঞ্জিন তৈরি নেই।")
            return
        }
        t.setLanguage(localeFor())
        val vs = (t.voices ?: emptySet<android.speech.tts.Voice>())
            .filter { it.locale.language == localeFor().language }
            .sortedBy { it.name }
        if (vs.isEmpty()) {
            setStatus("এই ভাষার কোনো গলা ফোনে নেই। Settings > Text-to-speech থেকে Google ভয়েস ডাউনলোড করুন।")
            return
        }
        val key = "local_voice_idx_" + lang()
        val idx = (prefs.getInt(key, -1) + 1) % vs.size
        prefs.edit().putInt(key, idx).putString("local_voice_" + lang(), vs[idx].name).apply()
        t.setVoice(vs[idx])
        t.setPitch(if (persona() == "Yamin") 0.8f else 1.2f)
        setStatus("গলা ${idx + 1}/${vs.size}: ${vs[idx].name}")
        val sample = if (lang() == "hi") "नमस्ते, यह आवाज़ कैसी लग रही है?" else "হ্যালো, এই গলাটা কেমন লাগছে?"
        t.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "sample")
    }

    private fun speakLocal(text: String) {
        if (!applyTtsLanguage()) {
            setStatus("উত্তর নিচে লেখা আছে। ফোনে ভয়েস ইনস্টল না থাকায় বলতে পারছি না।")
            afterSpeech()
            return
        }
        setStatus("বলছি...")
        orb.mode = OrbView.Mode.SPEAKING
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u1")
    }
}
