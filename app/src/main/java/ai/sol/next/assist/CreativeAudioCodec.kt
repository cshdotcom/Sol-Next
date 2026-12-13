package ai.sol.next.assist

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class CreativeAudioResult(
    val wave:File,val rate:Int,val channels:Int,val firstUs:Long,val video:Boolean,val videoCompatible:Boolean,
) {
    val millis get()=(wave.length()-44L)*1000L/(rate*channels*2)
}

internal object CreativeAudioCodec {
    private fun MediaFormat.mime()=getString(MediaFormat.KEY_MIME).orEmpty()
    private fun MediaExtractor.track(prefix:String)=(0 until trackCount).firstOrNull {getTrackFormat(it).mime().startsWith(prefix)}

    suspend fun decode(context:Context,uri:Uri,dir:File,mix:Float):CreativeAudioResult {
        require(uri.scheme=="content")
        val job=currentCoroutineContext()
        val source=MediaExtractor()
        var codec:MediaCodec?=null
        val file=File.createTempFile("Clean_",".wav",dir)
        var success=false
        try {
            source.setDataSource(context,uri,null)
            val index=source.track("audio/") ?: error("No audio")
            val video=source.track("video/")!=null
            val format=source.getTrackFormat(index)
            if(format.containsKey(MediaFormat.KEY_DURATION))require(format.getLong(MediaFormat.KEY_DURATION)<=CreativeSound.MAX_US)
            source.selectTrack(index)
            val firstUs=source.sampleTime.coerceAtLeast(0)
            var processed=0
            var dsp:CreativeSound?=null
            var timelineFits=true
            RandomAccessFile(file,"rw").use { output->
                output.seek(44)
                fun consume(input:ByteBuffer,actual:MediaFormat,time:Long) {
                    job.ensureActive()
                    val rate=actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val channels=actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val kind=if(actual.containsKey(MediaFormat.KEY_PCM_ENCODING))actual.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        else AudioFormat.ENCODING_PCM_16BIT
                    val filter=dsp ?: CreativeSound(rate,channels,mix).also {dsp=it}
                    check(filter.rate==rate && filter.channels==channels)
                    val expected=firstUs+processed*1_000_000L/(rate*channels*2)
                    if(kotlin.math.abs(time-expected)>120000L)timelineFits=false
                    require(input.remaining()<=2_000_000)
                    val pcm=filter.clean(CreativeSound.pcm(input,kind))
                    require(pcm.size<=2_000_000)
                    processed+=pcm.size*2
                    require(processed<=CreativeSound.MAX_BYTES && processed*1_000_000L/(rate*channels*2)<=CreativeSound.MAX_US)
                    val b=ByteBuffer.allocate(pcm.size*2).order(ByteOrder.LITTLE_ENDIAN)
                    b.asShortBuffer().put(pcm)
                    output.write(b.array())
                }
                if(format.mime()=="audio/raw") {
                    val bytes=ByteBuffer.allocateDirect(1024*1024)
                    while(true) {
                        job.ensureActive();bytes.clear()
                        val n=source.readSampleData(bytes,0)
                        if(n<0)break
                        bytes.position(0);bytes.limit(n)
                        consume(bytes,format,source.sampleTime);source.advance()
                    }
                } else {
                    val decoder=MediaCodec.createDecoderByType(format.mime())
                    codec=decoder
                    decoder.configure(format,null,null,0);decoder.start()
                    val info=MediaCodec.BufferInfo()
                    var eos=false
                    while(true) {
                        job.ensureActive()
                        if(!eos) {
                            val i=decoder.dequeueInputBuffer(10000)
                            if(i>=0){
                                val buffer=checkNotNull(decoder.getInputBuffer(i));buffer.clear()
                                val n=source.readSampleData(buffer,0)
                                if(n<0){decoder.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eos=true}
                                else {
                                    require(source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED==0)
                                    decoder.queueInputBuffer(i,0,n,source.sampleTime.coerceAtLeast(0),0);source.advance()
                                }
                            }
                        }
                        val i=decoder.dequeueOutputBuffer(info,10000)
                        if(i<0)continue
                        try {
                            if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                val bytes=checkNotNull(decoder.getOutputBuffer(i))
                                bytes.position(info.offset);bytes.limit(info.offset+info.size)
                                consume(bytes,decoder.outputFormat,info.presentationTimeUs)
                            }
                        } finally {decoder.releaseOutputBuffer(i,false)}
                        if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)break
                    }
                }
                output.seek(0);output.write(checkNotNull(dsp).header(processed));output.fd.sync()
            }
            val filter=checkNotNull(dsp)
            check(file.length()==44L+processed)
            job.ensureActive()
            success=true
            return CreativeAudioResult(file,filter.rate,filter.channels,firstUs,video,video && timelineFits)
        } finally {
            runCatching {codec?.stop()};runCatching {codec?.release()};runCatching {source.release()}
            if(!success)file.delete()
        }
    }

    /** Copy the original video samples and replace only the first audio track with AAC-LC.
     * Keep the real timestamp offsets; reject interrupted timelines instead of exporting desynced video. */
    suspend fun video(context:Context,uri:Uri,audio:CreativeAudioResult,dir:File):File {
        require(uri.scheme=="content" && audio.videoCompatible)
        val job=currentCoroutineContext()
        val input=MediaExtractor()
        val target=File.createTempFile("Clean_",".mp4",dir)
        var encoder:MediaCodec?=null
        var writer:MediaMuxer?=null
        var successful=false
        try {
            input.setDataSource(context,uri,null)
            val track=input.track("video/") ?: error("No video")
            input.selectTrack(track)
            val vf=input.getTrackFormat(track)
            require(vf.mime() in setOf("video/avc","video/hevc","video/mp4v-es"))
            val origin=minOf(audio.firstUs,input.sampleTime.coerceAtLeast(0))
            val mux=MediaMuxer(target.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            writer=mux
            if(vf.containsKey(MediaFormat.KEY_ROTATION))mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            val v=mux.addTrack(vf)
            val af=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,audio.rate,audio.channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE,if(audio.channels==2)160000 else 96000)
                setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            val codec=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder=codec
            codec.configure(af,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start()
            var soundTrack=-1
            val videoInfo=MediaCodec.BufferInfo()
            var videoBuffer=ByteBuffer.allocateDirect(1024*1024)
            var videoCount=0
            var audioCount=0
            fun flushVideo(until:Long) {
                while(input.sampleTime>=0 && input.sampleTime<=until) {
                    job.ensureActive()
                    val size=input.sampleSize
                    require(size in 1..16L*1024*1024 && target.length()<400L*1024*1024)
                    require(input.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED==0)
                    if(size>videoBuffer.capacity())videoBuffer=ByteBuffer.allocateDirect(size.toInt())
                    videoBuffer.clear()
                    val n=input.readSampleData(videoBuffer,0)
                    check(n==size.toInt())
                    val flags=if(input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC!=0)MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    videoInfo.set(0,n,(input.sampleTime-origin).coerceAtLeast(0),flags)
                    mux.writeSampleData(v,videoBuffer,videoInfo);videoCount++;input.advance()
                }
            }
            RandomAccessFile(audio.wave,"r").use { wav->
                wav.seek(44)
                var eos=false
                val info=MediaCodec.BufferInfo()
                val pcm=ByteArray(1024*audio.channels*2)
                while(true) {
                    job.ensureActive()
                    if(!eos) {
                        val i=codec.dequeueInputBuffer(10000)
                        if(i>=0) {
                            val buffer=checkNotNull(codec.getInputBuffer(i));buffer.clear()
                            val time=(wav.filePointer-44)*1_000_000L/(audio.channels*2*audio.rate)
                            val n=wav.read(pcm,0,minOf(buffer.remaining(),pcm.size))
                            if(n<0){codec.queueInputBuffer(i,0,0,time,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eos=true}
                            else {check(n>0 && n%(audio.channels*2)==0);buffer.put(pcm,0,n);codec.queueInputBuffer(i,0,n,time,0)}
                        }
                    }
                    val i=codec.dequeueOutputBuffer(info,10000)
                    if(i==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        check(soundTrack<0);soundTrack=mux.addTrack(codec.outputFormat);mux.start()
                    } else if(i>=0) {
                        try {
                            if(info.size>0 && info.presentationTimeUs>=0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                check(soundTrack>=0)
                                val absolute=info.presentationTimeUs+audio.firstUs
                                flushVideo(absolute)
                                info.presentationTimeUs=absolute-origin
                                mux.writeSampleData(soundTrack,checkNotNull(codec.getOutputBuffer(i)),info)
                                audioCount++
                            }
                        } finally {codec.releaseOutputBuffer(i,false)}
                        if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)break
                    }
                }
            }
            flushVideo(Long.MAX_VALUE)
            check(videoCount>0 && audioCount>0)
            mux.stop();mux.release();writer=null
            val checkFile=MediaExtractor()
            try {
                checkFile.setDataSource(target.path)
                check(checkFile.track("audio/")!=null && checkFile.track("video/")!=null)
            } finally {checkFile.release()}
            job.ensureActive();successful=true
            return target
        } finally {
            runCatching {encoder?.stop()};runCatching {encoder?.release()}
            runCatching {input.release()};runCatching {writer?.release()}
            if(!successful)target.delete()
        }
    }
}
