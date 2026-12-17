package com.nomad.reader

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.util.*
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private var availableVoices: List<Voice> = emptyList()
    private var defaultThaiMaleVoice: Voice? = null
    private var defaultBritishMaleVoice: Voice? = null
    private var isAutoLanguageMode = true

    private lateinit var prefs: SharedPreferences
    private var currentDocUri: String? = null
    private var sleepTimer: CountDownTimer? = null
    private var isTimerRunning = false

    private lateinit var spinnerVoices: Spinner
    private lateinit var seekRate: SeekBar
    private lateinit var seekPitch: SeekBar
    private lateinit var tvRate: TextView
    private lateinit var tvPitch: TextView
    private lateinit var tvStatus: TextView
    private lateinit var recyclerStory: RecyclerView
    private lateinit var btnPlayPause: Button
    private lateinit var btnTimer: Button

    private var paragraphs = mutableListOf<String>()
    private var tocEntries = mutableListOf<Pair<String, Int>>()
    private var tocLineMap = mutableMapOf<Int, Int>()

    private var currentIndex = 0
    private var isPlaying = false
    private var speechRate = 0.95f
    private var speechPitch = 0.92f
    private var savedVoicePos = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: StoryAdapter

    private val openDocxLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            try {
                contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            loadDocxFromUri(it, isAutoReload = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("NomadReaderPrefs", Context.MODE_PRIVATE)
        speechRate = prefs.getFloat("speech_rate", 0.95f)
        speechPitch = prefs.getFloat("speech_pitch", 0.92f)
        savedVoicePos = prefs.getInt("voice_pos", 0)

        spinnerVoices = findViewById(R.id.spinnerVoices)
        seekRate = findViewById(R.id.seekRate)
        seekPitch = findViewById(R.id.seekPitch)
        tvRate = findViewById(R.id.tvRate)
        tvPitch = findViewById(R.id.tvPitch)
        tvStatus = findViewById(R.id.tvStatus)
        recyclerStory = findViewById(R.id.recyclerStory)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnTimer = findViewById(R.id.btnTimer)

        // Sync saved speed & pitch to UI
        seekRate.progress = ((speechRate - 0.5f) * 100).toInt().coerceIn(0, seekRate.max)
        seekPitch.progress = ((speechPitch - 0.5f) * 100).toInt().coerceIn(0, seekPitch.max)
        tvRate.text = String.format(Locale.US, "ความเร็ว: %.2fx", speechRate)
        tvPitch.text = String.format(Locale.US, "ทุ้ม: %.2f", speechPitch)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NomadReader::TTSWakeLock")

        tts = TextToSpeech(this, this, "com.google.android.tts")

        paragraphs.add("ยินดีต้อนรับครับกัปตัน! กดปุ่ม '📂 เปิด .docx' ด้านบนเพื่อเลือกไฟล์นิยายได้เลยครับ")
        paragraphs.add("Welcome back, Captain. Both Thai and British English voices are ready, along with Auto-Bookmark and Sleep Timer.")

        adapter = StoryAdapter(paragraphs) { clickedIndex ->
            val targetIdx = tocLineMap[clickedIndex] ?: clickedIndex
            jumpToParagraph(targetIdx, autoPlay = true)
        }
        recyclerStory.layoutManager = LinearLayoutManager(this)
        recyclerStory.adapter = adapter

        findViewById<Button>(R.id.btnOpenFile).setOnClickListener {
            openDocxLauncher.launch(arrayOf(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "*/*"
            ))
        }

        findViewById<Button>(R.id.btnToc).setOnClickListener { showTocDialog() }
        btnTimer.setOnClickListener { showSleepTimerDialog() }

        findViewById<Button>(R.id.btnPrev).setOnClickListener {
            if (currentIndex > 0) jumpToParagraph(currentIndex - 1, isPlaying)
        }
        findViewById<Button>(R.id.btnNext).setOnClickListener {
            if (currentIndex < paragraphs.size - 1) jumpToParagraph(currentIndex + 1, isPlaying)
        }

        btnPlayPause.setOnClickListener {
            if (isPlaying) pauseReading() else startReading()
        }

        seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                speechRate = 0.5f + (progress / 100f)
                tvRate.text = String.format(Locale.US, "ความเร็ว: %.2fx", speechRate)
                prefs.edit().putFloat("speech_rate", speechRate).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                speechPitch = 0.5f + (progress / 100f)
                tvPitch.text = String.format(Locale.US, "ทุ้ม: %.2f", speechPitch)
                prefs.edit().putFloat("speech_pitch", speechPitch).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Auto-reload last opened file if available
        val lastUriStr = prefs.getString("last_doc_uri", null)
        if (!lastUriStr.isNullOrEmpty()) {
            try {
                val uri = Uri.parse(lastUriStr)
                loadDocxFromUri(uri, isAutoReload = true)
            } catch (_: Exception) {}
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("th", "TH")
            ttsReady = true

            val allVoices = tts.voices ?: emptySet()
            val thaiList = allVoices.filter { it.locale.language == "th" }.sortedBy { it.name }
            val ukList = allVoices.filter {
                it.locale.language == "en" && it.locale.country.equals("GB", ignoreCase = true)
            }.sortedBy { it.name }

            defaultThaiMaleVoice = thaiList.firstOrNull {
                it.name.contains("htm", true) || it.name.contains("male", true)
            } ?: thaiList.firstOrNull()

            defaultBritishMaleVoice = ukList.firstOrNull {
                it.name.contains("gbd", true) || it.name.contains("rjs", true) || it.name.contains("male", true)
            } ?: ukList.firstOrNull()

            availableVoices = thaiList + ukList

            val voiceLabels = mutableListOf("🤖 อัตโนมัติ (ชายไทย + ชาย British UK)")
            availableVoices.forEachIndexed { idx, v ->
                val langBadge = if (v.locale.language == "th") "TH" else "UK"
                val toneTag = when {
                    v.name.contains("htm", true) || v.name.contains("gbd", true) ||
                    v.name.contains("rjs", true) || v.name.contains("male", true) -> " [โทนชาย/ทุ้ม]"
                    v.name.contains("network", true) -> " [ออนไลน์ HD]"
                    else -> ""
                }
                voiceLabels.add("[$langBadge] เสียงที่ ${idx + 1}: ${v.name}$toneTag")
            }

            val spinnerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, voiceLabels)
            spinnerVoices.adapter = spinnerAdapter

            val safePos = savedVoicePos.coerceIn(0, voiceLabels.size - 1)
            spinnerVoices.setSelection(safePos)

            spinnerVoices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    prefs.edit().putInt("voice_pos", pos).apply()
                    if (pos == 0) {
                        isAutoLanguageMode = true
                    } else {
                        isAutoLanguageMode = false
                        val selectedVoice = availableVoices[pos - 1]
                        tts.language = selectedVoice.locale
                        tts.voice = selectedVoice
                    }
                    if (isPlaying) speakCurrentParagraph()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    handler.post {
                        if (isPlaying) {
                            if (currentIndex < paragraphs.size - 1) {
                                currentIndex++
                                saveBookmark()
                                adapter.setActiveIndex(currentIndex)
                                recyclerStory.smoothScrollToPosition(currentIndex)
                                handler.postDelayed({ speakCurrentParagraph() }, 380)
                            } else {
                                pauseReading()
                                tvStatus.text = "อ่านจบทั้งเล่มเรียบร้อยแล้วครับกัปตัน!"
                            }
                        }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {}
            })
        } else {
            tvStatus.text = "ไม่สามารถเริ่มต้นระบบเสียง TTS ได้ กรุณาตรวจสอบ Google TTS ในเครื่อง"
        }
    }

    private fun saveBookmark() {
        currentDocUri?.let { uriStr ->
            prefs.edit()
                .putString("last_doc_uri", uriStr)
                .putInt("bookmark_$uriStr", currentIndex)
                .apply()
        }
    }

    private fun loadDocxFromUri(uri: Uri, isAutoReload: Boolean) {
        try {
            pauseReading()
            val extracted = mutableListOf<String>()
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val zip = ZipInputStream(inputStream)
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        extracted.addAll(parseWordDocumentXml(zip))
                        break
                    }
                    entry = zip.nextEntry
                }
            }

            if (extracted.isNotEmpty()) {
                currentDocUri = uri.toString()
                prefs.edit().putString("last_doc_uri", currentDocUri).apply()

                paragraphs.clear()
                paragraphs.addAll(extracted)
                buildSmartToc()

                val savedIndex = prefs.getInt("bookmark_$currentDocUri", 0)
                currentIndex = if (savedIndex in paragraphs.indices) savedIndex else 0

                adapter.setActiveIndex(currentIndex)
                adapter.notifyDataSetChanged()
                recyclerStory.scrollToPosition(currentIndex)

                val resumeMsg = if (currentIndex > 0) " • วาร์ปมาที่ย่อหน้า ${currentIndex + 1}" else ""
                tvStatus.text = "โหลดสำเร็จ ${paragraphs.size} ย่อหน้า • ${tocEntries.size} ตอน$resumeMsg"
                if (!isAutoReload) {
                    Toast.makeText(this, "โหลดสำเร็จ$resumeMsg", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            if (!isAutoReload) {
                Toast.makeText(this, "เกิดข้อผิดพลาดในการอ่านไฟล์: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun parseWordDocumentXml(inputStream: InputStream): List<String> {
        val list = mutableListOf<String>()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(inputStream, "UTF-8")

        var eventType = parser.eventType
        val currentPara = StringBuilder()
        var inParagraph = false

        while (eventType != XmlPullParser.END_DOCUMENT) {
            val tagName = parser.name
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    if (tagName == "w:p") {
                        inParagraph = true
                        currentPara.clear()
                    } else if (tagName == "w:t" && inParagraph) {
                        currentPara.append(parser.nextText())
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (tagName == "w:p" && inParagraph) {
                        val line = currentPara.toString().trim()
                        if (line.isNotEmpty()) {
                            list.add(line)
                        }
                        inParagraph = false
                    }
                }
            }
            eventType = parser.next()
        }
        return list
    }

    private fun buildSmartToc() {
        tocEntries.clear()
        tocLineMap.clear()

        val chapterRegex = Regex("^(•\\s*)?(บทที่|ตอนพิเศษ|ตอนที่|ภาคพิเศษ|บทนำ|บทส่งท้าย|Chapter|Part|Prologue|Epilogue)\\s*.*", RegexOption.IGNORE_CASE)
        val rawMatches = mutableListOf<Pair<String, Int>>()

        paragraphs.forEachIndexed { idx, text ->
            if (chapterRegex.containsMatchIn(text) && text.length <= 130) {
                val cleanTitle = text.replace(Regex("^[•\\-\\s]+"), "").trim()
                rawMatches.add(Pair(cleanTitle, idx))
            }
        }

        val grouped = linkedMapOf<String, MutableList<Int>>()
        for ((title, idx) in rawMatches) {
            grouped.getOrPut(title) { mutableListOf() }.add(idx)
        }

        for ((title, indices) in grouped) {
            val actualContentIndex = indices.last()
            tocEntries.add(Pair(title, actualContentIndex))
            if (indices.size > 1) {
                for (i in 0 until indices.size - 1) {
                    tocLineMap[indices[i]] = actualContentIndex
                }
            }
        }
    }

    private fun showTocDialog() {
        if (tocEntries.isEmpty()) {
            Toast.makeText(this, "ไม่พบหัวข้อตอน กรุณาเปิดไฟล์ .docx ก่อนครับ", Toast.LENGTH_SHORT).show()
            return
        }
        val titles = tocEntries.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("📑 สารบัญตอนทั้งหมด (${tocEntries.size} ตอน)")
            .setItems(titles) { _, which ->
                val targetIndex = tocEntries[which].second
                jumpToParagraph(targetIndex, autoPlay = true)
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf("15 นาที", "30 นาที", "45 นาที", "60 นาที", "ยกเลิกตัวจับเวลา")
        val minutes = intArrayOf(15, 30, 45, 60, 0)

        AlertDialog.Builder(this)
            .setTitle("⏱ ตั้งเวลาปิดเสียงอัตโนมัติ")
            .setItems(options) { _, which ->
                sleepTimer?.cancel()
                val mins = minutes[which]
                if (mins == 0) {
                    isTimerRunning = false
                    btnTimer.text = "⏱"
                    Toast.makeText(this, "ยกเลิกตัวจับเวลาแล้วครับ", Toast.LENGTH_SHORT).show()
                } else {
                    isTimerRunning = true
                    val millis = mins * 60 * 1000L
                    sleepTimer = object : CountDownTimer(millis, 60000L) {
                        override fun onTick(remainingMs: Long) {
                            val remMin = ((remainingMs + 59999L) / 60000L).toInt()
                            btnTimer.text = "⏱${remMin}น."
                        }
                        override fun onFinish() {
                            isTimerRunning = false
                            btnTimer.text = "⏱"
                            pauseReading()
                            saveBookmark()
                            tvStatus.text = "ครบเวลาที่ตั้งไว้แล้ว พักผ่อนฝันดีครับกัปตัน!"
                            Toast.makeText(this@MainActivity, "ครบเวลา Sleep Timer แล้วครับ", Toast.LENGTH_SHORT).show()
                        }
                    }.start()
                    Toast.makeText(this, "ตั้งเวลาปิดอัตโนมัติใน $mins นาทีครับ", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun jumpToParagraph(index: Int, autoPlay: Boolean) {
        if (index in paragraphs.indices) {
            currentIndex = index
            saveBookmark()
            adapter.setActiveIndex(currentIndex)
            recyclerStory.scrollToPosition(currentIndex)
            if (autoPlay) startReading()
        }
    }

    private fun startReading() {
        if (!ttsReady || paragraphs.isEmpty()) return
        isPlaying = true
        btnPlayPause.text = "⏸ พักชั่วคราว"
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }
        speakCurrentParagraph()
    }

    private fun pauseReading() {
        isPlaying = false
        btnPlayPause.text = "▶ อ่านต่อ"
        handler.removeCallbacksAndMessages(null)
        saveBookmark()
        if (ttsReady) tts.stop()
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    private fun isEnglishParagraph(text: String): Boolean {
        val thaiChars = text.count { it in '\u0E00'..'\u0E7F' }
        val latinChars = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        return latinChars > 0 && thaiChars == 0
    }

    private fun speakCurrentParagraph() {
        if (!isPlaying || currentIndex !in paragraphs.indices) return
        val rawText = paragraphs[currentIndex]

        if (isAutoLanguageMode) {
            if (isEnglishParagraph(rawText)) {
                tts.language = Locale.UK
                defaultBritishMaleVoice?.let { tts.voice = it }
            } else {
                tts.language = Locale("th", "TH")
                defaultThaiMaleVoice?.let { tts.voice = it }
            }
        }

        val langIndicator = if (isEnglishParagraph(rawText) && isAutoLanguageMode) "[UK]" else ""
        tvStatus.text = "กำลังอ่าน $langIndicator [${currentIndex + 1}/${paragraphs.size}]: $rawText"

        val processedText = rawText
            .replace("...", " , ")
            .replace("…", " , ")
            .replace("—", " , ")
            .replace("ฮ่าๆๆ", "ฮ่า ฮ่า ฮ่า!")

        val dynamicPitch = if (rawText.contains("ฮ่า") || rawText.contains("หัวเราะ")) {
            (speechPitch + 0.06f).coerceAtMost(1.3f)
        } else {
            speechPitch
        }

        tts.setSpeechRate(speechRate)
        tts.setPitch(dynamicPitch)

        val params = Bundle()
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "utt_$currentIndex")
        tts.speak(processedText, TextToSpeech.QUEUE_FLUSH, params, "utt_$currentIndex")
    }

    override fun onDestroy() {
        sleepTimer?.cancel()
        pauseReading()
        if (::tts.isInitialized) {
            tts.shutdown()
        }
        super.onDestroy()
    }

    inner class StoryAdapter(
        private val items: List<String>,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<StoryAdapter.VH>() {

        private var activeIndex = 0

        fun setActiveIndex(idx: Int) {
            val prev = activeIndex
            activeIndex = idx
            notifyItemChanged(prev)
            notifyItemChanged(activeIndex)
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvText: TextView = view.findViewById(android.R.id.text1)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                id = android.R.id.text1
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(24, 20, 24, 20)
                textSize = 17f
                setLineSpacing(8f, 1.15f)
            }
            return VH(tv)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val text = items[position]
            val isTocJump = tocLineMap.containsKey(position)
            holder.tvText.text = if (isTocJump) "$text  [วาร์ปไปเนื้อหา ➔]" else text

            if (position == activeIndex) {
                holder.tvText.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.highlight_bg))
                holder.tvText.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.amber_light))
            } else {
                holder.tvText.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
                holder.tvText.setTextColor(
                    if (isTocJump) ContextCompat.getColor(this@MainActivity, R.color.amber_primary)
                    else ContextCompat.getColor(this@MainActivity, R.color.text_main)
                )
            }

            holder.tvText.setOnClickListener { onClick(position) }
        }

        override fun getItemCount(): Int = items.size
    }
}
