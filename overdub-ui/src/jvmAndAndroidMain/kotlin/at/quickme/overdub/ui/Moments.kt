package at.quickme.overdub.ui

import java.text.DateFormat
import java.util.Date

internal actual fun momentText(epochMillis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMillis))
