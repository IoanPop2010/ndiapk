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

    private val listener: (List<String>) -> Unit = { names ->
        adapter.update(names)
        status.text = buildStatus(names.size)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        ipInput = findViewById(R.id.ipInput)
        chips = findViewById(R.id.ipChips)
        ipsLabel = findViewById(R.id.ipsLabel)

        val list = findViewById<ListView>(R.id.sourceList)
        list.emptyView = findViewById(R.id.emptyView)
        adapter = SourceAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val name = adapter.getItem(pos)
            startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_SOURCE, name))
        }

        findViewById<MaterialButton>(R.id.addIpBtn).setOnClickListener { addIp() }
        ipInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                addIp(); true
            } else false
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
        NdiHub.initError?.let { return it }
        val v = if (NdiHub.ndiVersion.isNotEmpty()) " · ${NdiHub.ndiVersion}" else ""
        return when (count) {
            0 -> getString(R.string.searching) + v
            1 -> "1 sursă găsită$v"
            else -> "$count surse găsite$v"
        }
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
        private var items: List<String> = emptyList()

        fun update(newItems: List<String>) {
            if (newItems != items) { items = newItems; notifyDataSetChanged() }
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_source, parent, false)
            val full = items[position]
            // NDI names look like "MACHINE (Source name)"
            val open = full.indexOf(" (")
            val (machine, src) = if (open > 0 && full.endsWith(")"))
                full.substring(0, open) to full.substring(open + 2, full.length - 1)
            else "" to full
            v.findViewById<TextView>(R.id.sourceName).text = src
            v.findViewById<TextView>(R.id.machineName).text = machine
            return v
        }
    }
}
