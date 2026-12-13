/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.voice.SolAcousticVad
import android.annotation.SuppressLint
import android.media.*
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal object SpokenAudio {
    class NoTrack:Exception()
    class Overrun:Exception()

    /** Decode one selected local track end to end. Keep just one short inference window in RAM. */
    suspend fun read(app:SolNextApp,uri:Uri,language:String,
                     append:(Long,String)->Unit):Long=withContext(Dispatchers.IO) {
        require(uri.scheme=="content")
        val extractor=MediaExtractor()
        var codec:MediaCodec?=null
        val output=ShortArray(16_000*16)
        var count=0
        var processed=0L
        var format:MediaFormat?=null
        var resampler:SpokenResampler?=null
        var rate=0
        val extra=ArrayList<Short>()
        fun add(sample:Short) {
            if(count<output.size)output[count++]=sample else extra+=sample
        }
        suspend fun flush() {
            if(count==0)return
            val offset=processed
            val audio=output.copyOf(count)
            processed+=count
            count=0
            val text=app.sharedLocalNeuralAsr.transcribeDeviceOnly(audio,language)
            withContext(Dispatchers.Main){append(offset/16000,text)}
            val copied=minOf(extra.size,output.size)
            for(i in 0 until copied) output[count++]=extra[i]
            if(copied>0)extra.subList(0,copied).clear()
        }
        fun install(f:MediaFormat) {
            val hz=f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if(rate!=hz) {
                resampler?.finish(::add)
                rate=hz;resampler=SpokenResampler(hz)
            }
            format=f
        }
        fun consume(buffer:ByteBuffer) {
            val f=checkNotNull(format)
            val channels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(channels in 1..32)
            val encoding=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else AudioFormat.ENCODING_PCM_16BIT
            val size=when(encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_FLOAT,AudioFormat.ENCODING_PCM_32BIT -> 4
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                else -> throw NoTrack()
            }
            val converter=checkNotNull(resampler)
            val emit:(Short)->Unit=::add
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            while(buffer.remaining()>=channels*size) {
                var sum=0
                repeat(channels) {
                    sum+=when(encoding) {
                        AudioFormat.ENCODING_PCM_FLOAT -> (buffer.float.coerceIn(-1f,1f)*32767f).roundToInt()
                        AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255)-128)*256
                        AudioFormat.ENCODING_PCM_32BIT -> buffer.int shr 16
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {buffer.get();buffer.short.toInt()}
                        else -> buffer.short.toInt()
                    }
                }
                converter.sample(sum/channels,emit)
            }
        }
        try {
            extractor.setDataSource(app,uri,null)
            val index=(0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
            } ?: throw NoTrack()
            val fmt=extractor.getTrackFormat(index)
            val mime=fmt.getString(MediaFormat.KEY_MIME) ?: throw NoTrack()
            extractor.selectTrack(index)
            install(fmt)
            if(mime=="audio/raw") {
                val direct=ByteBuffer.allocateDirect(1024*1024)
                while(true) {
                    ensureActive()
                    direct.clear()
                    val n=extractor.readSampleData(direct,0)
                    if(n<0)break
                    direct.position(0);direct.limit(n)
                    consume(direct)
                    while(count==output.size)flush()
                    if(!extractor.advance()) break
                }
            } else {
                val decoder=MediaCodec.createDecoderByType(mime)
                codec=decoder
                decoder.configure(fmt,null,null,0)
                decoder.start()
                val info=MediaCodec.BufferInfo()
                var inputEnded=false
                var lastMove=SystemClock.elapsedRealtime()
                while(true) {
                    ensureActive()
                    if(!inputEnded) {
                        val input=decoder.dequeueInputBuffer(8000)
                        if(input>=0) {
                            val into=checkNotNull(decoder.getInputBuffer(input))
                            into.clear()
                            val size=extractor.readSampleData(into,0)
                            if(size<0) {
                                inputEnded=true
                                decoder.queueInputBuffer(input,0,0,0L,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else {
                                decoder.queueInputBuffer(input,0,size,extractor.sampleTime.coerceAtLeast(0L),0)
                                extractor.advance()
                            }
                            lastMove=SystemClock.elapsedRealtime()
                        }
                    }
                    val indexOut=decoder.dequeueOutputBuffer(info,8000L)
                    when {
                        indexOut==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> install(decoder.outputFormat)
                        indexOut>=0 -> {
                            try {
                                if(info.size>0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0) {
                                    val data=checkNotNull(decoder.getOutputBuffer(indexOut))
                                    data.position(info.offset);data.limit(info.offset+info.size)
                                    consume(data)
                                }
                            } finally {decoder.releaseOutputBuffer(indexOut,false)}
                            while(count==output.size)flush()
                            lastMove=SystemClock.elapsedRealtime()
                            if((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0)break
                        }
                        SystemClock.elapsedRealtime()-lastMove>15000L -> throw NoTrack()
                    }
                }
            }
            resampler?.finish(::add)
            while(count>0)flush()
            if(processed==0L)throw NoTrack()
            processed
        } finally {
            runCatching {codec?.stop()};runCatching {codec?.release()};extractor.release()
        }
    }

    /** Live microphone only. Never claims to be a telephony or cross-app playback track. */
    @SuppressLint("MissingPermission")
    suspend fun listen(app:SolNextApp,lang:String,stop:AtomicBoolean,onLine:(String)->Unit) = coroutineScope {
        val queue=Channel<ShortArray>(4)
        val worker=launch(Dispatchers.Default) {
            for(audio in queue) {
                val text=app.sharedLocalNeuralAsr.transcribeDeviceOnly(audio,lang)
                if(text.isNotBlank())withContext(Dispatchers.Main){onLine(text)}
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
                require(min>0)
                val audio=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,maxOf(min*2,32000))
                try {
                    check(audio.state==AudioRecord.STATE_INITIALIZED)
                    val vad=SolAcousticVad()
                    val block=ShortArray(320)
                    val words=ShortArray(16000*7)
                    var length=0
                    var talking=false
                    fun deliver() {
                        if(talking && length>=2400 && !queue.trySend(words.copyOf(length)).isSuccess) throw Overrun()
                        length=0;talking=false
                    }
                    audio.startRecording()
                    check(audio.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                    while(!stop.get()) {
                        ensureActive()
                        val n=audio.read(block,0,block.size,AudioRecord.READ_BLOCKING)
                        check(n>0)
                        if(length+n>words.size)deliver()
                        block.copyInto(words,length,0,n);length+=n
                        val result=vad.processFrame(block,n)
                        if(result.isSpeech || result.event==SolAcousticVad.VadEvent.SPEECH_START)talking=true
                        if(!talking && length>6400) {
                            words.copyInto(words,0,length-4800,length);length=4800
                        }
                        if(result.endpointCommitted || length>=words.size)deliver()
                    }
                    deliver()
                } finally {runCatching {audio.stop()};audio.release()}
            }
        } finally {queue.close()}
        worker.join()
    }
}
