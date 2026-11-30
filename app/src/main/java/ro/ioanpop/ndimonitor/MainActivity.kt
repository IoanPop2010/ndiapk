package ro.ioanpop.ndimonitor

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var ipInput: TextInputEditText
    private lateinit var chips: ChipGroup
    private lateinit var ipsLabel: TextView
    private lateinit var adapter: SourceAdapter

    private val ipRegex = Regex(
        "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$"
    )

    private lateinit var manualStatus: TextView

    private val listener: () -> Unit = {
        val list = NdiHub.sources()
        adapter.update(list)
        status.text = buildStatus(list.size)
        val ms = NdiHub.manualStatus()
        manualStatus.text = ms
        manualStatus.visibility = if (ms.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        ipInput = findViewById(R.id.ipInput)
        chips = findViewById(R.id.ipChips)
        ipsLabel = findViewById(R.id.ipsLabel)
        manualStatus = findViewById(R.id.manualStatus)

        val list = findViewById<ListView>(R.id.sourceList)
        list.emptyView = findViewById(R.id.emptyView)
        adapter = SourceAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val src = adapter.getItem(pos)
            startActivity(Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_NAME, src.name)
                .putExtra(ViewerActivity.EXTRA_URL, src.url))
        }

        findViewById<MaterialButton>(R.id.addIpBtn).setOnClickListener { addIp() }
        ipInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                addIp(); true
            } else false
        }
        findViewById<MaterialButton>(R.id.cameraBtn).setOnClickListener {
            startActivity(Intent(this, CameraActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.refreshBtn).setOnClickListener {
            NdiHub.refresh()
            status.text = getString(R.string.searching)
        }

        renderChips()
    }

    override fun onStart() {
        super.onStart()
        NdiHub.addListener(listener)
    }

    override fun onStop() {
        NdiHub.removeListener(listener)
        super.onStop()
    }

    private fun buildStatus(count: Int): String {
        val first = when (count) {
            0 -> getString(R.string.searching)
            1 -> "1 sursă găsită"
            else -> "$count surse găsite"
        }
        val ndi = NdiHub.ndiError?.let { "NDI: $it" }
            ?: NdiHub.ndiVersion.takeIf { it.isNotEmpty() }?.let { "NDI ${it.substringAfterLast(' ')}" }
            ?: "NDI: se încarcă…"
        return "$first\nTelefon: ${NdiHub.phoneIp()} · mDNS: ${NdiHub.nsdState} · $ndi"
    }

    private fun addIp() {
        val raw = ipInput.text?.toString()?.trim().orEmpty()
        if (!ipRegex.matches(raw)) {
            ipInput.error = getString(R.string.invalid_ip)
            return
        }
        if (NdiHub.addIp(raw)) {
            Toast.makeText(this, "Caut surse NDI pe $raw…", Toast.LENGTH_SHORT).show()
        }
        ipInput.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(ipInput.windowToken, 0)
        renderChips()
    }

    private fun renderChips() {
        chips.removeAllViews()
        val ips = synchronized(NdiHub.manualIps) { NdiHub.manualIps.toList() }
        ipsLabel.visibility = if (ips.isEmpty()) View.GONE else View.VISIBLE
        chips.visibility = if (ips.isEmpty()) View.GONE else View.VISIBLE
        ips.forEach { ip ->
            chips.addView(Chip(this).apply {
                text = ip
                isCloseIconVisible = true
                setOnCloseIconClickListener {
                    NdiHub.removeIp(ip)
                    renderChips()
                }
            })
        }
    }

    private inner class SourceAdapter : BaseAdapter() {
        private var items: List<NdiSource> = emptyList()

        fun update(newItems: List<NdiSource>) {
            if (newItems != items) { items = newItems; notifyDataSetChanged() }
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_source, parent, false)
            val src = items[position]
            v.findViewById<TextView>(R.id.sourceName).text = src.label
            val sub = listOf(src.machine, src.url, src.origin).filter { it.isNotEmpty() }.joinToString(" · ")
            v.findViewById<TextView>(R.id.machineName).text = sub
            return v
        }
    }
}
