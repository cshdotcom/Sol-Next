package ai.sol.next

import ai.sol.next.core.graph.*
import ai.sol.next.session.SolStepExecutionStore
import ai.sol.next.session.SolStepSessionRunner
import ai.sol.next.superapp.*
import android.graphics.*
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Isolated package, offline fixture, no account or external data. */
internal object WorkflowProbe {
    suspend fun run(app:SolNextApp):Bundle {
        check(app.packageName=="ai.sol.next.coretest" && !app.hasConfiguredModelApi())
        check(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork==null)
        val out=Bundle()
        val templates=SolStarterSkills.parse(app.assets.open("sol_starter_skills.json").bufferedReader().use {it.readText()})
        check(templates.size==12 && templates.map{it.id}.distinct().size==12)
        out.putInt("localTemplates",templates.size)
        val store=SolStepExecutionStore(app)
        val id=UUID.randomUUID().toString()
        val draft=checkNotNull(LocalTeaching.parse(id,store.ownerScope(),"教你一个流程：查阅；1. 今日安排；2. 查看我的偏好"))
        val skill=LocalTeaching.confirm(draft,store.ownerScope(),LocalTeaching.digest(draft))
        store.saveSkill(skill)
        val saved=checkNotNull(store.loadSkill(id))
        val state=LocalTeaching.instantiate(saved,store.ownerScope(),id)
        val runner=store.open(id,state.goal,state.steps.map{it.definition.copy(confirmationRequired=true)})
        val control=SolStepSessionRunner.bind(app,runner)
        val revision=runner.progress.value.revision
        check(!control.start(false,revision) && !control.start(true,revision+1) && control.start(true,revision))
        withTimeout(25000L){control.running.first{!it}}
        val rows=store.library().runs.single{it.id==id}.steps
        out.putString("localWorkflow",rows.joinToString {it.status.name})
        check(rows.size==2 && rows.all{it.status==StepStatus.VERIFIED && it.attempts==1})
        check(rows.map{it.evidence!!.id}.distinct().size==2)
        val bitmap=Bitmap.createBitmap(1140,600,Bitmap.Config.ARGB_8888)
        val data=ByteArrayOutputStream()
        try {
            val canvas=Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.BLACK;textSize=55f }
            listOf("Invoice No: 111223344","Date 2026-11-12","TOTAL USD 123.45").forEachIndexed{i,line->canvas.drawText(line,64f,125f+i*160f,paint)}
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,data))
        } finally {bitmap.recycle()}
        val file=app.fileAssistant.saveBytes("docs","Fixture","png",data.toByteArray(),"image/png",autoSaveToGallery=false)
        try {
            val row=ReceiptLocalOcr.read(app,file,1).single()
            out.putString("receiptText",row.raw.take(180))
            out.putString("receiptAmount",row.amount)
            check("123" in row.raw && !row.reviewed)
            check(runCatching{ReceiptReview.csv(listOf(row))}.isFailure)
            val fixed=row.copy(amount="123.45",currency="USD",date="2026-11-12",invoice="111223344",reviewed=true)
            val duplicate=fixed.copy(id="duplicate")
            check(ReceiptReview.duplicates(listOf(fixed,duplicate)).size==2)
            val csv=ReceiptReview.csv(listOf(fixed,duplicate.copy(excluded=true)))
            val audit=ExpenseCsvAudit.audit(csv)
            check(audit.rows==1 && audit.totals["USD"]=="123.45")
            val zone=java.time.ZoneId.of("Asia/Shanghai")
            val calendar=ReceiptCalendar.parseIcs(
                "BEGIN:VCALENDAR\nBEGIN:VEVENT\nDTSTART:20261111T150000Z\nDTEND:20261111T170000Z\nSUMMARY:TripFixture\nEND:VEVENT\nEND:VCALENDAR",
                "offline-fixture.ics",zone)
            val report=ReceiptCalendar.report(listOf(fixed),calendar,zone,"en")
            check("TripFixture" in report && "offline-fixture.ics" in report)
            out.putBoolean("receiptCalendarMatch",true)
            out.putBoolean("receiptVerified",true)
        } finally {app.fileAssistant.deleteFile(file.id)}
        return out
    }
}
