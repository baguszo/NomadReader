package com.nomad.reader

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Bundle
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
    private var thaiVoices: List<Voice> = emptyList()

    private lateinit var spinnerVoices: Spinner
    private lateinit var seekRate: SeekBar
    private lateinit var seekPitch: SeekBar
    private lateinit var tvRate: TextView
    private lateinit var tvPitch: TextView
    private lateinit var tvStatus: TextView
    private lateinit var recyclerStory: RecyclerView
    private lateinit var btnPlayPause: Button

    private var paragraphs = mutableListOf<String>()
    private var tocEntries = mutableListOf<Pair<String, Int>>()
    private var tocLineMap = mutableMapOf<Int, Int>()

    private var currentIndex = 0
    private var isPlaying = false
    private var speechRate = 0.95f
    private var speechPitch = 0.92f

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var adapter: StoryAdapter

    private val openDocxLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let { loadDocxFromUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spinnerVoices = findViewById(R.id.spinnerVoices)
        seekRate = findViewById(R.id.seekRate)
        seekPitch = findViewById(R.id.seekPitch)
        tvRate = findViewById(R.id.tvRate)
        tvPitch = findViewById(R.id.tvPitch)
        tvStatus = findViewById(R.id.tvStatus)
        recyclerStory = findViewById(R.id.recyclerStory)
        btnPlayPause = findViewById(R.id.btnPlayPause)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NomadReader::TTSWakeLock")

        tts = TextToSpeech(this, this, "com.google.android.tts")

        paragraphs.add("ยินดีต้อนรับครับกัปตัน! กดปุ่ม '📂 เปิด .docx' ด้านบนเพื่อเลือกไฟล์นิยายแด๊กกบฉบับรวมเล่มได้เลยครับ")
        paragraphs.add("แอปนี้เชื่อมต่อตรงกับระบบเสียงในเครื่อง Android สามารถเลือกเสียงผู้ชายภาษาไทย และล็อกหน้าจอฟังต่อเนื่องได้ยาวๆ ครับ")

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
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                speechPitch = 0.5f + (progress / 100f)
                tvPitch.text = String.format(Locale.US, "ทุ้ม: %.2f", speechPitch)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("th", "TH")
            ttsReady = true

            val allVoices = tts.voices ?: emptySet()
            thaiVoices = allVoices.filter { it.locale.language == "th" }
                .sortedBy { it.name }

            val voiceLabels = if (thaiVoices.isNotEmpty()) {
                thaiVoices.mapIndexed { idx, v ->
                    val tag = when {
                        v.name.contains("htm", true) || v.name.contains("male", true) -> " [โทนชาย/ทุ้ม]"
                        v.name.contains("network", true) -> " [ออนไลน์ HD]"
                        else -> " [เสียงในเครื่อง]"
                    }
                    "เสียงที่ ${idx + 1}: ${v.name}$tag"
                }
            } else {
                listOf("เสียงภาษาไทยเริ่มต้นของระบบ (th-TH)")
            }

            val spinnerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, voiceLabels)
            spinnerVoices.adapter = spinnerAdapter

            val maleIdx = thaiVoices.indexOfFirst { it.name.contains("htm", true) || it.name.contains("male", true) }
            if (maleIdx >= 0) {
                spinnerVoices.setSelection(maleIdx)
                tts.voice = thaiVoices[maleIdx]
            }

            spinnerVoices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (thaiVoices.isNotEmpty() && pos < thaiVoices.size) {
                        tts.voice = thaiVoices[pos]
                        if (isPlaying) speakCurrentParagraph()
                    }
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

    private fun loadDocxFromUri(uri: Uri) {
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
                paragraphs.clear()
                paragraphs.addAll(extracted)
                buildSmartToc()
                currentIndex = 0
                adapter.setActiveIndex(0)
                adapter.notifyDataSetChanged()
                recyclerStory.scrollToPosition(0)
                tvStatus.text = "โหลดสำเร็จ ${paragraphs.size} ย่อหน้า • พบสารบัญ ${tocEntries.size} ตอน"
                Toast.makeText(this, "โหลดนิยายสำเร็จ (${tocEntries.size} ตอน)", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "เกิดข้อผิดพลาดในการอ่านไฟล์: ${e.message}", Toast.LENGTH_LONG).show()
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

        val chapterRegex = Regex("^(•\\s*)?(บทที่|ตอนพิเศษ|ตอนที่|ภาคพิเศษ|บทนำ|บทส่งท้าย)\\s*.*")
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

    private fun jumpToParagraph(index: Int, autoPlay: Boolean) {
        if (index in paragraphs.indices) {
            currentIndex = index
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
        if (ttsReady) tts.stop()
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    private fun speakCurrentParagraph() {
        if (!isPlaying || currentIndex !in paragraphs.indices) return
        val rawText = paragraphs[currentIndex]
        tvStatus.text = "กำลังอ่าน [${currentIndex + 1}/${paragraphs.size}]: $rawText"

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
