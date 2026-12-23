/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 *
 * Adapted from Mika (https://github.com/wangzan101/mika, Apache-2.0):
 * universal Android MediaCodec H.264 encoder factory (hardware-first, software fallback)
 * for devices whose vendor codec names are omitted from libwebrtc's built-in allowlist.
 */

package org.webrtc;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import java.util.ArrayList;
import java.util.Map;

/**
 * Accepts any Android `video/avc` encoder on the handset (preferring hardware-accelerated codecs,
 * falling back to software AVC) so WebRTC H.264 works across MediaTek, Kirin, Xiaomi, OPPO, vivo,
 * and emulator builds where `HardwareVideoEncoderFactory`'s short vendor prefix list returns none.
 * Placed in `org.webrtc` because `HardwareVideoEncoder`'s constructor is package-private.
 */
public final class AnyH264EncoderFactory implements VideoEncoderFactory {
    private static final String AVC = "video/avc";
    private final MediaCodecInfo codec = pick();

    private static MediaCodecInfo pick() {
        MediaCodecInfo fallback = null;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                boolean avc = false;
                for (String t : info.getSupportedTypes()) {
                    if (AVC.equalsIgnoreCase(t)) {
                        avc = true;
                        break;
                    }
                }
                if (!avc) continue;
                Integer yuv = MediaCodecUtils.selectColorFormat(
                        MediaCodecUtils.ENCODER_COLOR_FORMATS,
                        info.getCapabilitiesForType(AVC));
                if (yuv == null) continue;
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && info.isHardwareAccelerated()) {
                    return info;
                }
                if (fallback == null) fallback = info;
            }
        } catch (Throwable ignored) {
            return fallback;
        }
        return fallback;
    }

    public String codecName() {
        return codec == null ? null : codec.getName();
    }

    @Override
    public VideoEncoder createEncoder(VideoCodecInfo input) {
        if (codec == null || input == null || !"H264".equalsIgnoreCase(input.name)) return null;
        Integer yuv = MediaCodecUtils.selectColorFormat(
                MediaCodecUtils.ENCODER_COLOR_FORMATS,
                codec.getCapabilitiesForType(AVC));
        if (yuv == null) return null;
        return new HardwareVideoEncoder(
                new MediaCodecWrapperFactoryImpl(),
                codec.getName(),
                VideoCodecMimeType.H264,
                null,
                yuv,
                input.params,
                3600,
                0,
                new BaseBitrateAdjuster(),
                null);
    }

    @Override
    public VideoCodecInfo[] getSupportedCodecs() {
        if (codec == null) return new VideoCodecInfo[0];
        Map<String, String> baseline = MediaCodecUtils.getCodecProperties(VideoCodecMimeType.H264, false);
        return new VideoCodecInfo[] { new VideoCodecInfo("H264", baseline, new ArrayList<>()) };
    }
}
