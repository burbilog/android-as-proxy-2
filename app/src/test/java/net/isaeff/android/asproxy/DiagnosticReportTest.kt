package net.isaeff.android.asproxy

import org.junit.Assert.*
import org.junit.Test

class DiagnosticReportTest {
    @Test fun reportRetainsSummaryAndNewestCompleteRecordsWithinUtf8Budget() {
        val header = "AAP2 transport diagnostics\nSlots: 9/64\n"
        val history = (0..200).joinToString("\n", postfix = "\n") {
            "event=$it " + "界".repeat(200)
        }
        val report = DiagnosticReport.boundedReport(header, history)
        assertTrue(report.startsWith(header))
        assertTrue(report.contains("event=200 "))
        assertFalse(report.contains("event=0 "))
        assertTrue(report.toByteArray(Charsets.UTF_8).size <= DiagnosticReport.REPORT_BYTES)
        assertFalse(report.contains('\uFFFD'))
    }

    @Test fun historyPagesPreserveAllRecordsInOrderAndBoundDisplaySize() {
        val history = (0..99).joinToString("\n", postfix = "\n") {
            "event=$it " + "x".repeat(500)
        }
        val pages = historyPages(history, 4096)
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.length <= 4096 })
        assertEquals(history, pages.joinToString(""))
        assertTrue(historyPages("").isEmpty())
    }
}
