package ai.sol.next.assist

import ai.sol.next.voice.SolAcousticVad
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** PCM16 per-channel noise reduction. Keep sample counts and time base unchanged for remux. */
internal class CreativeSound(val rate:Int,val channels:Int,private val mix:Float) {
    init {require(rate in 8000..96000 && channels in 1..2 && mix in 0f..1f)}
    private val dsp=Array(channels){SolAcousticVad(sampleRate=rate)}
    fun clean(input:ShortArray):ShortArray {
        require(input.size%channels==0)
        val output=ShortArray(input.size)
        val frames=input.size/channels
        val block=(rate/50).coerceAtLeast(1)
        for(start in 0 until frames step block) {
            val n=minOf(block,frames-start)
            for(c in 0 until channels) {
                val mono=ShortArray(n){input[(start+it)*channels+c]}
                dsp[c].processFrame(mono)
                val clean=dsp[c].denoisePcm16(mono)
                for(i in 0 until n) {
                    val v=mono[i]+mix*(clean[i]-mono[i])
                    output[(start+i)*channels+c]=v.roundToInt().coerceIn(-32768,32767).toShort()
                }
            }
        }
        return output
    }
    fun header(dataSize:Int):ByteArray {
        require(dataSize in 1..MAX_BYTES && dataSize%(channels*2)==0)
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt(36+dataSize);put("WAVEfmt ".toByteArray());putInt(16)
            putShort(1);putShort(channels.toShort());putInt(rate);putInt(rate*channels*2)
            putShort((channels*2).toShort());putShort(16);put("data".toByteArray());putInt(dataSize)
        }.array()
    }
    companion object {
        const val MAX_BYTES=120*1024*1024
        const val MAX_US=900_000_000L
        fun pcm(bytes:ByteBuffer,format:Int):ShortArray {
            val buffer=bytes.slice().order(ByteOrder.LITTLE_ENDIAN)
            return when(format) {
                2->{require(buffer.remaining()%2==0);ShortArray(buffer.remaining()/2).also {buffer.asShortBuffer().get(it)}}
                3->ShortArray(buffer.remaining()){(((buffer.get().toInt() and 255)-128)*256).toShort()}
                4->{require(buffer.remaining()%4==0);ShortArray(buffer.remaining()/4){
                    val f=buffer.float
                    if(f.isFinite())(f.coerceIn(-1f,1f)*32767).roundToInt().toShort() else 0
                }}
                else->error("PCM")
            }
        }
    }
}
