package ai.sol.next.core.graph

import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable data class TaughtSkill(val id:String,val owner:String,val name:String,val instructions:List<String> = emptyList(),
    val confirmedDigest:String="",val publicationState:String="local",val publicationError:String="")
object LocalTeaching {
    private val header=Regex("""^(?:教你一个流程|教你一个技能|教你个流程|教你个技能|教你一个新流程|教学|记住这个流程|(?:teach workflow|teach you a workflow|научу процессу|новый навык))\s*[:：]\s*([^\n；;]{1,80})[\n；;]+([\s\S]+)$""",RegexOption.IGNORE_CASE)
    private val parameter=Regex("""\{\{\s*([\p{L}\p{N}_][\p{L}\p{N}_ .-]{0,47}?)\s*\}\}""")
    private val numbering=Regex("""^\d+(?:[、)]|[.](?!\d))\s*""")
    fun parameters(lines:List<String>)=lines.flatMap { line ->
        parameter.findAll(line).map { it.groupValues[1] }
    }.distinct()
    /** Expand a reviewed template once. Answers are data, never another step list. */
    fun fill(lines:List<String>,values:Map<String,String>):List<String>? {
        if(parameters(lines).any { key ->
            val answer=values[key]
            answer.isNullOrBlank() || answer.any { it in "\r\n\u0085\u2028\u2029" }
        })return null
        return lines.map { line -> parameter.replace(line) { m -> values.getValue(m.groupValues[1]).trim() } }
    }
    fun digest(skill:TaughtSkill):String = MessageDigest.getInstance("SHA-256")
        .digest((skill.id+"\n"+skill.owner+"\n"+skill.name+"\n"+skill.instructions.joinToString("\n")).toByteArray())
        .joinToString("") { "%02x".format(it) }
    fun record(skill:TaughtSkill,instruction:String):TaughtSkill {
        require(instruction.isNotBlank())
        return skill.copy(instructions=skill.instructions+instruction.trim(),confirmedDigest="",publicationState="local",publicationError="")
    }
    /** Recognizes explicit teaching text; numbered or semicolon-separated steps are preserved verbatim. */
    fun parse(id:String,owner:String,text:String):TaughtSkill? {
        val m=header.matchEntire(text.trim()) ?: return null
        val steps=m.groupValues[2].split(Regex("[\n；;]+")).map { it.trim().replaceFirst(numbering,"") }.filter { it.isNotEmpty() }
        if(steps.isEmpty() || m.groupValues[1].isBlank())return null
        return TaughtSkill(id,owner,m.groupValues[1].trim(),steps)
    }
    fun confirm(skill:TaughtSkill,owner:String,reviewedDigest:String):TaughtSkill {
        require(skill.owner==owner && skill.instructions.isNotEmpty() && reviewedDigest==digest(skill))
        return skill.copy(confirmedDigest=reviewedDigest)
    }
    fun instantiate(skill:TaughtSkill,owner:String,newRunId:String):StepExecutionState {
        require(skill.owner==owner && skill.confirmedDigest==digest(skill) && skill.instructions.isNotEmpty())
        return StepExecution.create(newRunId,owner,skill.name,skill.instructions.mapIndexed { i,text ->
            StepDefinition("${skill.id}/$i",text,dependsOn=if(i==0)emptyList() else listOf("${skill.id}/${i-1}"))
        })
    }
    fun publicationFailed(skill:TaughtSkill,message:String)=skill.copy(publicationState="failed",publicationError=message.take(240))
}
