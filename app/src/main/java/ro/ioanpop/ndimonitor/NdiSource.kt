package ro.ioanpop.ndimonitor

/**
 * @param name   NDI name, usually "MACHINE (Source)"
 * @param url    "ip:port" used for a direct connection (may be empty)
 * @param origin where it was found
 */
data class NdiSource(val name: String, val url: String, val origin: String) {
    val machine: String get() = name.substringBefore(" (", "").takeIf { name.endsWith(")") } ?: ""
    val label: String get() =
        if (machine.isNotEmpty()) name.substring(machine.length + 2, name.length - 1) else name
}
