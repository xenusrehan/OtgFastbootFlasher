package com.example.otgfastbootflasher.core.firmware

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

data class MtkFlashConfig(
    val sourceName: String,
    val project: String?,
    val platform: String?,
    val storageType: String?,
    val scatterFileName: String?,
    val dagent: String?,
)

data class MtkScatterPartition(
    val partitionName: String,
    val fileName: String,
    val isDownload: Boolean,
    val type: String?,
)

data class MtkScatter(
    val sourceName: String,
    val platform: String?,
    val project: String?,
    val storageType: String?,
    val partitions: List<MtkScatterPartition>,
)

/**
 * Read-only, XXE-hardened parser for MediaTek SP Flash Tool v6 `flash.xml` and `*scatter*.xml` manifests.
 *
 * Used strictly to map ROM `.img` files to Fastboot partitions when flashing over an unlocked bootloader;
 * never executes any binary or download agent (`DA_BR.bin`).
 */
object MtkScatterParser {
    private val FORBIDDEN_XML = Regex("<!\\s*(DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)

    /**
     * MediaTek boot-chain, identity, calibration, and low-level firmware partition base names that must NEVER be
     * auto-flashed from an MTK scatter file (especially readback/dump scatters where every partition has
     * `is_download=true`). `lk` is included here so it can only ever be flashed deliberately via the manual Flash tab.
     */
    val NEVER_AUTO_FLASH_BASES: Set<String> = setOf(
        "pgpt", "sgpt", "preloader", "preloader_raw", "efuse", "nvcfg", "nvdata", "nvram",
        "proinfo", "protect1", "protect2", "persist", "seccfg", "frp", "tee", "gz", "scp",
        "sspm", "mcupm", "dpm", "spmfw", "pi_img", "cam_vpu1", "cam_vpu2", "cam_vpu3",
        "md1img", "audio_dsp", "connsys_wifi", "connsys_bt", "connsys_gnss", "boot_para",
        "expdb", "otp", "sec1", "misc", "para", "lk", "userdata", "metadata",
    )

    fun isFlashXmlFileName(name: String): Boolean =
        name.substringAfterLast('/').equals("flash.xml", ignoreCase = true)

    fun isScatterFileName(name: String): Boolean {
        val base = name.substringAfterLast('/').lowercase()
        return base.endsWith(".xml") && base.contains("scatter")
    }

    fun isMtkXmlFileName(name: String): Boolean =
        isFlashXmlFileName(name) || isScatterFileName(name)

    fun parseFlashXml(sourceName: String, xmlText: String): MtkFlashConfig? {
        val doc = parseSecureXml(xmlText) ?: return null
        val root = doc.documentElement ?: return null
        val project = firstText(root, "project")
        val platform = firstText(root, "chip-name") ?: firstText(root, "platform")
        val storage = firstText(root, "storage-type") ?: firstText(root, "storage")
        val scatterRaw = firstText(root, "scatter")
        val scatterBase = scatterRaw?.replace('\\', '/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val dagent = firstText(root, "dagent")
        if (project == null && platform == null && scatterBase == null) return null
        return MtkFlashConfig(
            sourceName = sourceName,
            project = project,
            platform = platform,
            storageType = storage,
            scatterFileName = scatterBase,
            dagent = dagent,
        )
    }

    fun parseScatterXml(sourceName: String, xmlText: String): MtkScatter? {
        val doc = parseSecureXml(xmlText) ?: return null
        val root = doc.documentElement ?: return null
        val platform = firstText(root, "platform")
        val project = firstText(root, "project")
        val storage = firstText(root, "storage")
            ?: firstAttr(root, "storage_type", "name")

        val nodes = root.getElementsByTagName("partition_index")
        val partitions = ArrayList<MtkScatterPartition>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val partName = firstDirectOrNestedText(el, "partition_name")?.trim().orEmpty()
            if (partName.isEmpty()) continue
            val fileName = firstDirectOrNestedText(el, "file_name")?.trim().orEmpty()
            val isDownload = firstDirectOrNestedText(el, "is_download")?.trim().equals("true", ignoreCase = true)
            val type = firstDirectOrNestedText(el, "type")?.trim()?.takeIf { it.isNotEmpty() }
            partitions += MtkScatterPartition(
                partitionName = partName,
                fileName = fileName,
                isDownload = isDownload,
                type = type,
            )
        }
        if (partitions.isEmpty()) return null
        return MtkScatter(
            sourceName = sourceName,
            platform = platform,
            project = project,
            storageType = storage,
            partitions = partitions,
        )
    }

    private fun parseSecureXml(xmlText: String): Document? {
        val trimmed = xmlText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.isEmpty() || !trimmed.startsWith("<")) return null
        if (FORBIDDEN_XML.containsMatchIn(trimmed)) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            factory.isValidating = false
            try { factory.isXIncludeAware = false } catch (_: Exception) { }
            try { factory.isExpandEntityReferences = false } catch (_: Exception) { }
            for (feature in listOf(
                "http://apache.org/xml/features/disallow-doctype-decl" to true,
                "http://xml.org/sax/features/external-general-entities" to false,
                "http://xml.org/sax/features/external-parameter-entities" to false,
                "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
            )) {
                try { factory.setFeature(feature.first, feature.second) } catch (_: Exception) { }
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
        } catch (_: Exception) {
            null
        }
    }

    private fun firstText(root: Element, tag: String): String? {
        val list = root.getElementsByTagName(tag)
        for (i in 0 until list.length) {
            val text = list.item(i)?.textContent?.trim()
            if (!text.isNullOrEmpty()) return text
        }
        return null
    }

    private fun firstAttr(root: Element, tag: String, attr: String): String? {
        val list = root.getElementsByTagName(tag)
        for (i in 0 until list.length) {
            val el = list.item(i) as? Element ?: continue
            val value = el.getAttribute(attr)?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    private fun firstDirectOrNestedText(parent: Element, tag: String): String? {
        val list = parent.getElementsByTagName(tag)
        if (list.length == 0) return null
        return list.item(0)?.textContent
    }
}
