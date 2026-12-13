package ai.sol.next.superapp

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.*

/** Only the review panel requests permission. Recheck it here in case it was revoked. */
internal object ReceiptCalendarAccess {
    suspend fun system(context:Context,rows:List<ReceiptReview.Row>,zone:ZoneId):ReceiptCalendar.Capture = withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
        if(context.checkSelfPermission(Manifest.permission.READ_CALENDAR)!=PackageManager.PERMISSION_GRANTED)
            return@withContext ReceiptCalendar.Capture("Android CalendarContract",events=emptyList(),gaps=listOf("UNAUTHORIZED"))
        val dates=rows.filterNot {it.excluded}.mapNotNull {runCatching{LocalDate.parse(it.date.trim())}.getOrNull()}
        require(dates.isNotEmpty())
        val first=dates.min();val until=dates.max().plusDays(1)
        require(java.time.temporal.ChronoUnit.DAYS.between(first,until)<=366)
        val uri=CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uri,first.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli())
        ContentUris.appendId(uri,until.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli())
        val columns=arrayOf(CalendarContract.Instances.TITLE,CalendarContract.Instances.BEGIN,CalendarContract.Instances.END,CalendarContract.Events.ALL_DAY)
        val events=mutableListOf<ReceiptCalendar.Event>();val gaps=mutableListOf<String>()
        try {
            val cursor=context.contentResolver.query(uri.build(),columns,null,null,CalendarContract.Instances.BEGIN+" ASC")
            if(cursor==null)gaps+="UNAUTHORIZED"
            cursor?.use { c->while(c.moveToNext()) {
                if(events.size>=1000){gaps+="LIMIT";break}
                val start=Instant.ofEpochMilli(c.getLong(1));val end=Instant.ofEpochMilli(c.getLong(2))
                val title=c.getString(0).orEmpty().take(300)
                if(c.getInt(3)==1)events+=ReceiptCalendar.Event(title,first=start.atZone(ZoneOffset.UTC).toLocalDate(),until=end.atZone(ZoneOffset.UTC).toLocalDate())
                else events+=ReceiptCalendar.Event(title,start,end)
            }}
        } catch(_:Exception){gaps+="UNAUTHORIZED"}
        ReceiptCalendar.Capture("Android CalendarContract · $first → $until",events=events,gaps=gaps,from=first,until=until)
    }
    suspend fun ics(context:Context,uri:Uri,zone:ZoneId):ReceiptCalendar.Capture=withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
        require(uri.scheme=="content")
        val name=context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {if(it.moveToFirst())it.getString(0) else null}.orEmpty().take(160)
        val bytes=context.contentResolver.openInputStream(uri)?.use {input->
            val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
            while(true){val count=input.read(buffer);if(count<0)break;require(out.size()+count<=2_000_000);out.write(buffer,0,count)};out.toByteArray()
        } ?: error("ICS unavailable")
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        val text=Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        ReceiptCalendar.parseIcs(text,"ICS $name · SHA-256 $hash",zone)
    }
}
