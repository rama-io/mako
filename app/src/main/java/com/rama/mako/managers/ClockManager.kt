package com.rama.mako.managers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.widget.TextView
import com.rama.bohio.util.LocaleHelper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ClockManager(
    private val timeTextView: TextView,
    private val dateTextView: TextView,
    context: Context
) {
    private val prefs = PrefsManager.getInstance(context)
    private val handler = Handler(Looper.getMainLooper())
    private val calendar = Calendar.getInstance()
    private val reusableDate = Date()

    private var cachedTimePattern: String? = null
    private var cachedTimeLocale: Locale? = null
    private var cachedTimeFormatter: SimpleDateFormat? = null
    private var lastTimeText: String? = null

    private var cachedDatePattern: String? = null
    private var cachedDateLocale: Locale? = null
    private var cachedDateFormatter: SimpleDateFormat? = null
    private var cachedSystemDateFormat: java.text.DateFormat? = null

    private var lastDateYear: Int = -1
    private var lastDateDayOfYear: Int = -1
    private var lastDateFormatPref: String? = null
    private var lastShowWeek: Boolean = false
    private var lastShowDay: Boolean = false
    private var lastDateLocale: Locale? = null
    private var lastDateText: String? = null

    private val runnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            calendar.timeInMillis = now
            reusableDate.time = now

            val locale = LocaleHelper.getCurrentLocale(dateTextView.resources.configuration)

            // --- Clock ---
            val clockFormatPref = prefs.getClockFormat()
            if (clockFormatPref != PrefsManager.ClockFormat.NONE) {
                if (timeTextView.visibility != View.VISIBLE) {
                    timeTextView.visibility = View.VISIBLE
                }

                val use24h = when (clockFormatPref) {
                    PrefsManager.ClockFormat.HOUR_24 -> true
                    PrefsManager.ClockFormat.HOUR_12 -> false
                    else -> DateFormat.is24HourFormat(timeTextView.context)
                }

                val pattern = if (use24h) "HH:mm" else "hh:mm a"
                val formatter = if (
                    cachedTimeFormatter != null &&
                    cachedTimePattern == pattern &&
                    cachedTimeLocale == locale
                ) {
                    cachedTimeFormatter!!
                } else {
                    SimpleDateFormat(pattern, locale).also {
                        cachedTimePattern = pattern
                        cachedTimeLocale = locale
                        cachedTimeFormatter = it
                    }
                }

                val formattedTime = formatter.format(reusableDate)
                if (formattedTime != lastTimeText) {
                    lastTimeText = formattedTime
                    timeTextView.text = formattedTime
                }
            } else if (timeTextView.visibility != View.GONE) {
                timeTextView.visibility = View.GONE
            }

            // --- Date ---
            val dateFormatPref = prefs.getDateFormat()
            if (dateFormatPref != PrefsManager.DateFormat.NONE) {
                if (dateTextView.visibility != View.VISIBLE) {
                    dateTextView.visibility = View.VISIBLE
                }

                val year = calendar.get(Calendar.YEAR)
                val dayOfYear = calendar.get(Calendar.DAY_OF_YEAR)
                val showWeek = prefs.isYearWeekVisible()
                val showDay = prefs.isYearDayVisible()

                if (lastDateText == null ||
                    year != lastDateYear ||
                    dayOfYear != lastDateDayOfYear ||
                    dateFormatPref != lastDateFormatPref ||
                    showWeek != lastShowWeek ||
                    showDay != lastShowDay ||
                    locale != lastDateLocale
                ) {
                    val datePattern = when (dateFormatPref) {
                        PrefsManager.DateFormat.YMD -> "yyyy-MM-dd"
                        PrefsManager.DateFormat.MDY -> "MM-dd-yyyy"
                        PrefsManager.DateFormat.DMY -> "dd-MM-yyyy"
                        else -> null
                    }

                    val formattedDate = if (datePattern != null) {
                        val formatter = if (
                            cachedDateFormatter != null &&
                            cachedDatePattern == datePattern &&
                            cachedDateLocale == locale
                        ) {
                            cachedDateFormatter!!
                        } else {
                            SimpleDateFormat(datePattern, locale).also {
                                cachedDatePattern = datePattern
                                cachedDateLocale = locale
                                cachedDateFormatter = it
                            }
                        }
                        formatter.format(reusableDate)
                    } else {
                        val sysFmt = cachedSystemDateFormat ?: DateFormat.getDateFormat(
                            dateTextView.context
                        ).also { cachedSystemDateFormat = it }
                        sysFmt.format(reusableDate)
                    }

                    val weekday = calendar.getDisplayName(
                        Calendar.DAY_OF_WEEK,
                        Calendar.LONG,
                        locale
                    ).orEmpty()

                    val sb = StringBuilder(40)
                    sb.append(weekday)
                    sb.append(" :: ").append(formattedDate)
                    if (showWeek) {
                        sb.append(" :: w-").append(calendar.get(Calendar.WEEK_OF_YEAR))
                    }
                    if (showDay) {
                        sb.append(" :: ").append(dayOfYear).append('/')
                            .append(calendar.getActualMaximum(Calendar.DAY_OF_YEAR))
                    }

                    val fullDateText = sb.toString().uppercase(locale)
                    lastDateYear = year
                    lastDateDayOfYear = dayOfYear
                    lastDateFormatPref = dateFormatPref
                    lastShowWeek = showWeek
                    lastShowDay = showDay
                    lastDateLocale = locale

                    if (fullDateText != lastDateText) {
                        lastDateText = fullDateText
                        dateTextView.text = fullDateText
                    }
                }
            } else if (dateTextView.visibility != View.GONE) {
                dateTextView.visibility = View.GONE
            }

            handler.postDelayed(this, delayUntilNextMinute(now))
        }
    }

    private fun delayUntilNextMinute(nowMillis: Long): Long {
        val remainder = nowMillis % 60_000L
        return (60_000L - remainder).coerceAtLeast(250L) + 25L
    }

    fun start() {
        handler.removeCallbacks(runnable)
        handler.post(runnable)
    }

    fun stop() = handler.removeCallbacks(runnable)
}