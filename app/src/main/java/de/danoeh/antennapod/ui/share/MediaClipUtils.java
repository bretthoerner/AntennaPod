package de.danoeh.antennapod.ui.share;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public class MediaClipUtils {
    private static final String TAG = "MediaClipUtils";
    private static final int DEFAULT_BUFFER_SIZE = 1024 * 1024;
    private static final long TIMEOUT_US = 5000L;
    private static final int VIDEO_WIDTH = 1080;
    private static final int VIDEO_HEIGHT = 1080;
    private static final int VIDEO_FPS = 1;
    private static final int VIDEO_BIT_RATE = 500_000;

    private static final int ATOM_MOOV = 0x6D6F6F76;
    private static final int ATOM_MDAT = 0x6D646174;
    private static final int ATOM_UDTA = 0x75647461;
    private static final int ATOM_STCO = 0x7374636F;
    private static final int ATOM_CO64 = 0x636F3634;
    private static final int ATOM_TRAK = 0x7472616B;
    private static final int ATOM_MDIA = 0x6D646961;
    private static final int ATOM_MINF = 0x6D696E66;
    private static final int ATOM_STBL = 0x7374626C;
    private static final int ATOM_EDTS = 0x65647473;

    private MediaClipUtils() {
    }

    public static String cleanFilePath(String path) {
        if (path != null && path.startsWith("file://")) {
            return Uri.parse(path).getPath();
        }
        return path;
    }

    public static String buildClipFileName(@Nullable String album, @Nullable String title) {
        return buildClipFileName(album, title, "m4a");
    }

    public static String buildClipFileName(@Nullable String album, @Nullable String title, String extension) {
        String cleanAlbum = sanitizeFileNamePart(album);
        String cleanTitle = sanitizeFileNamePart(title);
        String baseName;
        if (!cleanAlbum.isEmpty() && !cleanTitle.isEmpty()) {
            baseName = cleanAlbum + " - " + cleanTitle;
        } else if (!cleanTitle.isEmpty()) {
            baseName = cleanTitle;
        } else if (!cleanAlbum.isEmpty()) {
            baseName = cleanAlbum;
        } else {
            return "clip_" + System.currentTimeMillis() + "." + extension;
        }
        if (baseName.length() > 100) {
            baseName = baseName.substring(0, 100).trim();
        }
        return baseName + "." + extension;
    }

    private static String sanitizeFileNamePart(@Nullable String input) {
        if (input == null) {
            return "";
        }
        String sanitized = input.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        while (sanitized.startsWith(".") || sanitized.endsWith(".")) {
            sanitized = sanitized.replaceAll("^\\.+|\\.+$", "").trim();
        }
        return sanitized;
    }

    public static boolean cropAudioFile(String inputPath, String outputPath, long startMs, long endMs) {
        inputPath = cleanFilePath(inputPath);
        outputPath = cleanFilePath(outputPath);

        if (inputPath == null || outputPath == null || startMs < 0 || endMs <= startMs) {
            Log.e(TAG, "Invalid parameters for cropping audio file");
            return false;
        }

        File inputFile = new File(inputPath);
        if (!inputFile.exists()) {
            Log.e(TAG, "Input file does not exist: " + inputPath);
            return false;
        }

        long startUs = startMs * 1000;
        long endUs = endMs * 1000;

        boolean directCopySuccess = tryDirectSampleCopy(inputPath, outputPath, startUs, endUs);
        if (directCopySuccess) {
            return true;
        }

        Log.i(TAG, "Direct copy not possible or failed. Transcoding clip to AAC...");
        return transcodeAudioClip(inputPath, outputPath, startUs, endUs);
    }

    private static boolean tryDirectSampleCopy(String inputPath, String outputPath, long startUs, long endUs) {
        MediaExtractor extractor = null;
        MediaMuxer muxer = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(inputPath);

            int audioTrackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat trackFormat = extractor.getTrackFormat(i);
                String mime = trackFormat.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    if (!MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime)) {
                        return false;
                    }
                    audioTrackIndex = i;
                    format = trackFormat;
                    break;
                }
            }

            if (audioTrackIndex < 0 || format == null) {
                return false;
            }

            extractor.selectTrack(audioTrackIndex);

            File outputFile = new File(outputPath);
            if (outputFile.exists() && !outputFile.delete()) {
                Log.w(TAG, "Could not delete existing file: " + outputPath);
            }

            muxer = new MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxerTrackIndex = muxer.addTrack(format);
            muxer.start();

            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            int bufferSize = DEFAULT_BUFFER_SIZE;
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufferSize = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
            }
            ByteBuffer buffer = ByteBuffer.allocateDirect(bufferSize);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            long firstSampleTimeUs = -1;

            while (true) {
                info.offset = 0;
                info.size = extractor.readSampleData(buffer, 0);
                if (info.size < 0) {
                    break;
                }

                long sampleTimeUs = extractor.getSampleTime();
                if (sampleTimeUs > endUs) {
                    break;
                }

                if (sampleTimeUs >= startUs) {
                    if (firstSampleTimeUs < 0) {
                        firstSampleTimeUs = sampleTimeUs;
                    }
                    info.presentationTimeUs = sampleTimeUs - firstSampleTimeUs;

                    int sampleFlags = extractor.getSampleFlags();
                    int bufferFlags = 0;
                    if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        bufferFlags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            && (sampleFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                        bufferFlags |= MediaCodec.BUFFER_FLAG_PARTIAL_FRAME;
                    }
                    info.flags = bufferFlags;

                    muxer.writeSampleData(muxerTrackIndex, buffer, info);
                }

                extractor.advance();
            }

            if (firstSampleTimeUs < 0) {
                return false;
            }
            muxer.stop();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Direct sample copy failed: " + e.getMessage());
            return false;
        } finally {
            if (extractor != null) {
                extractor.release();
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable e) {
                    Log.e(TAG, "Error releasing muxer", e);
                }
            }
        }
    }

    private static MediaCodec createEncoder(int sampleRate, int channelCount) throws IOException {
        MediaFormat outputFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate, channelCount);
        outputFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        outputFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
        return encoder;
    }

    private static boolean transcodeAudioClip(String inputPath, String outputPath, long startUs, long endUs) {
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;

        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(inputPath);

            int audioTrackIndex = -1;
            MediaFormat inputFormat = null;
            String inputMime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat trackFormat = extractor.getTrackFormat(i);
                String mime = trackFormat.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrackIndex = i;
                    inputFormat = trackFormat;
                    inputMime = mime;
                    break;
                }
            }

            if (audioTrackIndex < 0 || inputFormat == null || inputMime == null) {
                return false;
            }

            extractor.selectTrack(audioTrackIndex);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            decoder = MediaCodec.createDecoderByType(inputMime);
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            final int defaultSampleRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            final int defaultChannelCount = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;

            int currentSampleRate = defaultSampleRate;
            int currentChannelCount = defaultChannelCount;

            File outputFile = new File(outputPath);
            if (outputFile.exists() && !outputFile.delete()) {
                Log.w(TAG, "Could not delete existing output file: " + outputPath);
            }
            muxer = new MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            int muxerTrackIndex = -1;
            boolean muxerStarted = false;

            boolean extractorEos = false;
            boolean decoderEos = false;
            boolean encoderEos = false;

            MediaCodec.BufferInfo decoderBufferInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encoderBufferInfo = new MediaCodec.BufferInfo();

            long firstPresentationUs = -1;
            int pendingDecoderIndex = -1;
            long currentPcmPtsUs = 0;
            boolean encoderInputEos = false;

            while (!encoderEos) {
                if (!extractorEos) {
                    int inputBufIndex = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inputBufIndex >= 0) {
                        ByteBuffer inputBuf = decoder.getInputBuffer(inputBufIndex);
                        if (inputBuf != null) {
                            int sampleSize = extractor.readSampleData(inputBuf, 0);
                            long sampleTimeUs = extractor.getSampleTime();
                            if (sampleSize < 0 || sampleTimeUs > endUs) {
                                decoder.queueInputBuffer(inputBufIndex, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractorEos = true;
                            } else {
                                decoder.queueInputBuffer(inputBufIndex, 0, sampleSize, sampleTimeUs, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                if (!decoderEos && pendingDecoderIndex < 0) {
                    int decoderStatus = decoder.dequeueOutputBuffer(decoderBufferInfo, TIMEOUT_US);
                    if (decoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat decFormat = decoder.getOutputFormat();
                        currentSampleRate = decFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                                ? decFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : defaultSampleRate;
                        currentChannelCount = decFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                                ? decFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : defaultChannelCount;
                        if (encoder == null) {
                            encoder = createEncoder(currentSampleRate, currentChannelCount);
                        }
                    } else if (decoderStatus >= 0) {
                        if ((decoderBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderEos = true;
                        }
                        pendingDecoderIndex = decoderStatus;
                        ByteBuffer pcmBuf = decoder.getOutputBuffer(pendingDecoderIndex);
                        if (pcmBuf != null) {
                            pcmBuf.position(decoderBufferInfo.offset);
                            pcmBuf.limit(decoderBufferInfo.offset + decoderBufferInfo.size);
                        }
                        currentPcmPtsUs = decoderBufferInfo.presentationTimeUs;
                    }
                }

                if (pendingDecoderIndex >= 0) {
                    ByteBuffer pcmBuf = decoder.getOutputBuffer(pendingDecoderIndex);
                    boolean withinRange = pcmBuf != null && decoderBufferInfo.size > 0
                            && decoderBufferInfo.presentationTimeUs >= startUs
                            && decoderBufferInfo.presentationTimeUs <= endUs;

                    if (withinRange) {
                        if (encoder == null) {
                            encoder = createEncoder(currentSampleRate, currentChannelCount);
                        }
                        int encoderInputIndex = encoder.dequeueInputBuffer(TIMEOUT_US);
                        if (encoderInputIndex >= 0) {
                            ByteBuffer encoderInputBuf = encoder.getInputBuffer(encoderInputIndex);
                            if (encoderInputBuf != null) {
                                encoderInputBuf.clear();
                                int toTransfer = Math.min(pcmBuf.remaining(), encoderInputBuf.remaining());
                                int bytesPerFrame = currentChannelCount * 2;
                                if (bytesPerFrame > 0 && toTransfer < pcmBuf.remaining()) {
                                    toTransfer = (toTransfer / bytesPerFrame) * bytesPerFrame;
                                }
                                if (toTransfer > 0) {
                                    int oldLimit = pcmBuf.limit();
                                    pcmBuf.limit(pcmBuf.position() + toTransfer);
                                    encoderInputBuf.put(pcmBuf);
                                    pcmBuf.limit(oldLimit);

                                    encoder.queueInputBuffer(encoderInputIndex, 0,
                                            toTransfer, currentPcmPtsUs, 0);

                                    int frames = bytesPerFrame > 0 ? toTransfer / bytesPerFrame : 0;
                                    currentPcmPtsUs += (currentSampleRate > 0)
                                            ? (frames * 1_000_000L / currentSampleRate) : 0;
                                }
                            }
                            if (!pcmBuf.hasRemaining()) {
                                decoder.releaseOutputBuffer(pendingDecoderIndex, false);
                                pendingDecoderIndex = -1;
                            }
                        }
                    } else {
                        decoder.releaseOutputBuffer(pendingDecoderIndex, false);
                        pendingDecoderIndex = -1;
                    }
                }

                if (decoderEos && pendingDecoderIndex < 0 && !encoderInputEos) {
                    if (encoder == null) {
                        encoder = createEncoder(currentSampleRate, currentChannelCount);
                    }
                    int encoderInputIndex = encoder.dequeueInputBuffer(TIMEOUT_US);
                    if (encoderInputIndex >= 0) {
                        encoder.queueInputBuffer(encoderInputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encoderInputEos = true;
                    }
                }

                if (encoder != null) {
                    int encoderStatus = encoder.dequeueOutputBuffer(encoderBufferInfo, TIMEOUT_US);
                    if (encoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            MediaFormat newFormat = encoder.getOutputFormat();
                            muxerTrackIndex = muxer.addTrack(newFormat);
                            muxer.start();
                            muxerStarted = true;
                        }
                    } else if (encoderStatus >= 0) {
                        if (muxerStarted) {
                            ByteBuffer encodedData = encoder.getOutputBuffer(encoderStatus);
                            if (encodedData != null && encoderBufferInfo.size > 0) {
                                if (firstPresentationUs < 0) {
                                    firstPresentationUs = encoderBufferInfo.presentationTimeUs;
                                }
                                encoderBufferInfo.presentationTimeUs =
                                        Math.max(0, encoderBufferInfo.presentationTimeUs - firstPresentationUs);

                                encodedData.position(encoderBufferInfo.offset);
                                encodedData.limit(encoderBufferInfo.offset + encoderBufferInfo.size);
                                muxer.writeSampleData(muxerTrackIndex, encodedData, encoderBufferInfo);
                            }
                        }
                        if ((encoderBufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderEos = true;
                        }
                        encoder.releaseOutputBuffer(encoderStatus, false);
                    }
                } else if (decoderEos && pendingDecoderIndex < 0) {
                    break;
                }
            }

            if (muxerStarted) {
                muxer.stop();
            }
            return muxerStarted;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Transcoding audio clip failed", e);
            return false;
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Throwable e) {
                    Log.d(TAG, "Error stopping decoder", e);
                }
                try {
                    decoder.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing decoder", e);
                }
            }
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Throwable e) {
                    Log.d(TAG, "Error stopping encoder", e);
                }
                try {
                    encoder.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing encoder", e);
                }
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing extractor", e);
                }
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing muxer", e);
                }
            }
        }
    }

    public static Bitmap renderStaticVideoFrame(@Nullable byte[] imageBytes,
                                                @Nullable String title,
                                                @Nullable String subtitle) {
        Bitmap frame = Bitmap.createBitmap(VIDEO_WIDTH, VIDEO_HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frame);
        canvas.drawColor(Color.parseColor("#141414"));

        float artSize = 620f;
        float artLeft = (VIDEO_WIDTH - artSize) / 2f;
        float artTop = 100f;
        RectF artRect = new RectF(artLeft, artTop, artLeft + artSize, artTop + artSize);
        float cornerRadius = 28f;

        Bitmap artwork = null;
        if (imageBytes != null && imageBytes.length > 0) {
            artwork = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.length);
        }

        if (artwork != null) {
            canvas.save();
            Path clipPath = new Path();
            clipPath.addRoundRect(artRect, cornerRadius, cornerRadius, Path.Direction.CW);
            canvas.clipPath(clipPath);
            float scale = Math.max(artSize / artwork.getWidth(), artSize / artwork.getHeight());
            float drawW = artwork.getWidth() * scale;
            float drawH = artwork.getHeight() * scale;
            float drawLeft = artLeft + (artSize - drawW) / 2f;
            float drawTop = artTop + (artSize - drawH) / 2f;
            RectF drawRect = new RectF(drawLeft, drawTop, drawLeft + drawW, drawTop + drawH);
            canvas.drawBitmap(artwork, null, drawRect, new Paint(Paint.FILTER_BITMAP_FLAG));
            canvas.restore();
            artwork.recycle();
        } else {
            Paint placeholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            placeholderPaint.setColor(Color.parseColor("#2A2A2A"));
            canvas.drawRoundRect(artRect, cornerRadius, cornerRadius, placeholderPaint);
        }

        float textWidth = VIDEO_WIDTH - 120f;
        float currentY = artTop + artSize + 56f;

        if (title != null && !title.trim().isEmpty()) {
            TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            titlePaint.setColor(Color.WHITE);
            titlePaint.setTextSize(42f);
            titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));

            StaticLayout titleLayout = StaticLayout.Builder
                    .obtain(title.trim(), 0, title.trim().length(), titlePaint, (int) textWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setLineSpacing(6f, 1f)
                    .build();

            canvas.save();
            canvas.translate(60f, currentY);
            titleLayout.draw(canvas);
            canvas.restore();
            currentY += titleLayout.getHeight() + 20f;
        }

        if (subtitle != null && !subtitle.trim().isEmpty()) {
            TextPaint subtitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            subtitlePaint.setColor(Color.parseColor("#B3FFFFFF"));
            subtitlePaint.setTextSize(30f);

            StaticLayout subtitleLayout = StaticLayout.Builder
                    .obtain(subtitle.trim(), 0, subtitle.trim().length(), subtitlePaint, (int) textWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(1)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();

            canvas.save();
            canvas.translate(60f, currentY);
            subtitleLayout.draw(canvas);
            canvas.restore();
        }

        return frame;
    }

    public static boolean createVideoClip(String inputAudioPath, String outputVideoPath,
                                          long startMs, long endMs,
                                          @Nullable byte[] imageBytes,
                                          @Nullable String title,
                                          @Nullable String subtitle) {
        inputAudioPath = cleanFilePath(inputAudioPath);
        outputVideoPath = cleanFilePath(outputVideoPath);
        if (inputAudioPath == null || outputVideoPath == null || startMs < 0 || endMs <= startMs) {
            Log.e(TAG, "Invalid parameters for creating video clip");
            return false;
        }

        File outputFile = new File(outputVideoPath);
        File tempAudioFile = new File(outputFile.getParentFile(), "tmp_audio_" + System.currentTimeMillis() + ".m4a");
        if (!cropAudioFile(inputAudioPath, tempAudioFile.getAbsolutePath(), startMs, endMs)) {
            return false;
        }

        MediaExtractor audioExtractor = null;
        MediaCodec videoEncoder = null;
        MediaMuxer muxer = null;
        Bitmap frameBitmap = null;

        try {
            audioExtractor = new MediaExtractor();
            audioExtractor.setDataSource(tempAudioFile.getAbsolutePath());
            int audioTrackIdx = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < audioExtractor.getTrackCount(); i++) {
                MediaFormat trackFormat = audioExtractor.getTrackFormat(i);
                String mime = trackFormat.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrackIdx = i;
                    audioFormat = trackFormat;
                    break;
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) {
                Log.e(TAG, "No audio track found in cropped clip");
                return false;
            }
            audioExtractor.selectTrack(audioTrackIdx);

            long durationUs = (endMs - startMs) * 1000L;
            if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = Math.max(durationUs, audioFormat.getLong(MediaFormat.KEY_DURATION));
            }
            int frameCount = Math.max(1, (int) Math.ceil(durationUs / 1_000_000.0 * VIDEO_FPS));

            frameBitmap = renderStaticVideoFrame(imageBytes, title, subtitle);
            int[] argb = new int[VIDEO_WIDTH * VIDEO_HEIGHT];
            frameBitmap.getPixels(argb, 0, VIDEO_WIDTH, 0, 0, VIDEO_WIDTH, VIDEO_HEIGHT);
            byte[] planeY = new byte[VIDEO_WIDTH * VIDEO_HEIGHT];
            byte[] planeU = new byte[(VIDEO_WIDTH / 2) * (VIDEO_HEIGHT / 2)];
            byte[] planeV = new byte[(VIDEO_WIDTH / 2) * (VIDEO_HEIGHT / 2)];
            argbToYuv420(argb, VIDEO_WIDTH, VIDEO_HEIGHT, planeY, planeU, planeV);
            frameBitmap.recycle();
            frameBitmap = null;

            MediaFormat videoFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            videoFormat.setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE);
            videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS);
            videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            videoEncoder.start();

            if (outputFile.exists() && !outputFile.delete()) {
                Log.w(TAG, "Could not delete existing video file: " + outputVideoPath);
            }
            muxer = new MediaMuxer(outputVideoPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxerVideoTrack = -1;
            int muxerAudioTrack = -1;
            boolean muxerStarted = false;

            int submittedFrames = 0;
            boolean encoderInputEos = false;
            boolean encoderOutputEos = false;
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

            while (!encoderOutputEos) {
                if (!encoderInputEos) {
                    int inputIndex = videoEncoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inputIndex >= 0) {
                        if (submittedFrames < frameCount) {
                            Image image = videoEncoder.getInputImage(inputIndex);
                            if (image != null) {
                                fillYuvImage(image, planeY, planeU, planeV, VIDEO_WIDTH, VIDEO_HEIGHT);
                                image.close();
                            }
                            long ptsUs = submittedFrames * (1_000_000L / VIDEO_FPS);
                            videoEncoder.queueInputBuffer(inputIndex, 0,
                                    (VIDEO_WIDTH * VIDEO_HEIGHT * 3) / 2, ptsUs, 0);
                            submittedFrames++;
                        } else {
                            videoEncoder.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encoderInputEos = true;
                        }
                    }
                }

                int outputIndex = videoEncoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        muxerVideoTrack = muxer.addTrack(videoEncoder.getOutputFormat());
                        muxerAudioTrack = muxer.addTrack(audioFormat);
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outputIndex >= 0) {
                    ByteBuffer encodedData = videoEncoder.getOutputBuffer(outputIndex);
                    if (muxerStarted && encodedData != null && bufferInfo.size > 0
                            && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        encodedData.position(bufferInfo.offset);
                        encodedData.limit(bufferInfo.offset + bufferInfo.size);
                        muxer.writeSampleData(muxerVideoTrack, encodedData, bufferInfo);
                    }
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderOutputEos = true;
                    }
                    videoEncoder.releaseOutputBuffer(outputIndex, false);
                }
            }

            if (!muxerStarted) {
                return false;
            }

            int audioBufSize = DEFAULT_BUFFER_SIZE;
            if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioBufSize = Math.max(audioBufSize, audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            ByteBuffer audioBuf = ByteBuffer.allocateDirect(audioBufSize);
            MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
            while (true) {
                audioInfo.offset = 0;
                audioInfo.size = audioExtractor.readSampleData(audioBuf, 0);
                if (audioInfo.size < 0) {
                    break;
                }
                audioInfo.presentationTimeUs = audioExtractor.getSampleTime();
                int flags = 0;
                if ((audioExtractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                }
                audioInfo.flags = flags;
                muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo);
                audioExtractor.advance();
            }

            muxer.stop();
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Failed to create video clip", e);
            return false;
        } finally {
            if (frameBitmap != null) {
                frameBitmap.recycle();
            }
            if (videoEncoder != null) {
                try {
                    videoEncoder.stop();
                } catch (Throwable e) {
                    Log.d(TAG, "Error stopping video encoder", e);
                }
                try {
                    videoEncoder.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing video encoder", e);
                }
            }
            if (audioExtractor != null) {
                try {
                    audioExtractor.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing audio extractor", e);
                }
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable e) {
                    Log.d(TAG, "Error releasing muxer", e);
                }
            }
            if (tempAudioFile.exists() && !tempAudioFile.delete()) {
                Log.w(TAG, "Could not delete temp audio file: " + tempAudioFile.getAbsolutePath());
            }
        }
    }

    private static void argbToYuv420(int[] argb, int width, int height,
                                     byte[] planeY, byte[] planeU, byte[] planeV) {
        int uvIndex = 0;
        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                int pixel = argb[j * width + i];
                int r = (pixel >> 16) & 0xFF;
                int g = (pixel >> 8) & 0xFF;
                int b = pixel & 0xFF;

                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                planeY[j * width + i] = (byte) Math.max(0, Math.min(255, y));

                if ((j & 1) == 0 && (i & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    planeU[uvIndex] = (byte) Math.max(0, Math.min(255, u));
                    planeV[uvIndex] = (byte) Math.max(0, Math.min(255, v));
                    uvIndex++;
                }
            }
        }
    }

    private static void fillYuvImage(Image image, byte[] planeY, byte[] planeU, byte[] planeV,
                                     int width, int height) {
        Image.Plane[] planes = image.getPlanes();
        copplaneY(planes[0], planeY, width, height);
        copplaneY(planes[1], planeU, width / 2, height / 2);
        copplaneY(planes[2], planeV, width / 2, height / 2);
    }

    private static void copplaneY(Image.Plane plane, byte[] src, int width, int height) {
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int pos = buf.position();

        if (pixelStride == 1 && rowStride == width) {
            buf.put(src, 0, width * height);
            return;
        }
        for (int row = 0; row < height; row++) {
            int rowStart = pos + row * rowStride;
            int srcRowStart = row * width;
            if (pixelStride == 1) {
                buf.position(rowStart);
                buf.put(src, srcRowStart, width);
            } else {
                for (int col = 0; col < width; col++) {
                    buf.put(rowStart + col * pixelStride, src[srcRowStart + col]);
                }
            }
        }
    }

    public static boolean embedMetadata(File file, @Nullable byte[] imageBytes,
                                        @Nullable String title, @Nullable String artist,
                                        @Nullable String album) {
        if (file == null || !file.exists()) {
            return false;
        }
        byte[] udtaAtom = buildUdtaAtom(imageBytes, title, artist, album);
        if (udtaAtom == null) {
            return true;
        }

        File tempFile = new File(file.getAbsolutePath() + ".tmp");
        try (RandomAccessFile in = new RandomAccessFile(file, "r");
                RandomAccessFile out = new RandomAccessFile(tempFile, "rw")) {

            long fileLen = in.length();
            long pos = 0;
            long moovPos = -1;
            long moovSize = -1;
            long mdatPos = -1;

            while (pos + 8 <= fileLen) {
                in.seek(pos);
                int size = in.readInt();
                int tag = in.readInt();
                long actualSize;
                if (size == 1) {
                    actualSize = in.readLong();
                } else if (size == 0) {
                    actualSize = fileLen - pos;
                } else {
                    actualSize = size & 0xFFFFFFFFL;
                }
                if (actualSize <= 0) {
                    break;
                }
                if (tag == ATOM_MOOV) {
                    moovPos = pos;
                    moovSize = actualSize;
                } else if (tag == ATOM_MDAT) {
                    mdatPos = pos;
                }
                pos += actualSize;
            }

            if (moovPos < 0 || moovSize <= 8 || moovSize > 50 * 1024 * 1024) {
                Log.w(TAG, "Valid moov atom not found");
                return false;
            }

            byte[] moovData = new byte[(int) moovSize];
            in.seek(moovPos);
            in.readFully(moovData);

            ByteBuffer moovBb = ByteBuffer.wrap(moovData);
            int childPos = 8;
            int existingUdtaPos = -1;
            int existingUdtaSize = 0;

            while (childPos + 8 <= moovData.length) {
                int s = moovBb.getInt(childPos);
                if (s <= 0 || childPos + s > moovData.length) {
                    break;
                }
                int t = moovBb.getInt(childPos + 4);
                if (t == ATOM_UDTA) {
                    existingUdtaPos = childPos;
                    existingUdtaSize = s;
                    break;
                }
                childPos += s;
            }

            int delta = udtaAtom.length - existingUdtaSize;
            if (moovPos < mdatPos && delta != 0) {
                updateChunkOffsets(moovData, 8, moovData.length, delta);
            }

            byte[] newMoovData = new byte[moovData.length + delta];
            if (existingUdtaPos >= 0) {
                System.arraycopy(moovData, 0, newMoovData, 0, existingUdtaPos);
                System.arraycopy(udtaAtom, 0, newMoovData, existingUdtaPos, udtaAtom.length);
                System.arraycopy(moovData, existingUdtaPos + existingUdtaSize, newMoovData,
                        existingUdtaPos + udtaAtom.length, moovData.length - (existingUdtaPos + existingUdtaSize));
            } else {
                System.arraycopy(moovData, 0, newMoovData, 0, moovData.length);
                System.arraycopy(udtaAtom, 0, newMoovData, moovData.length, udtaAtom.length);
            }
            ByteBuffer.wrap(newMoovData).putInt(0, newMoovData.length);

            copyFileRange(in, out, 0, moovPos);
            out.write(newMoovData);
            copyFileRange(in, out, moovPos + moovSize, fileLen - (moovPos + moovSize));

        } catch (IOException e) {
            Log.e(TAG, "Failed to embed metadata in audio clip", e);
            if (tempFile.exists() && !tempFile.delete()) {
                Log.w(TAG, "Could not delete temporary metadata file: " + tempFile.getAbsolutePath());
            }
            return false;
        }

        if (tempFile.exists() && tempFile.length() > 0) {
            if (file.delete() && tempFile.renameTo(file)) {
                return true;
            } else if (tempFile.renameTo(file)) {
                return true;
            }
        }
        return false;
    }

    private static void copyFileRange(RandomAccessFile in, RandomAccessFile out, long start, long length)
            throws IOException {
        if (length <= 0) {
            return;
        }
        in.seek(start);
        byte[] buf = new byte[64 * 1024];
        long remaining = length;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int read = in.read(buf, 0, toRead);
            if (read < 0) {
                break;
            }
            out.write(buf, 0, read);
            remaining -= read;
        }
    }

    private static void updateChunkOffsets(byte[] buf, int start, int end, int delta) {
        int p = start;
        ByteBuffer bb = ByteBuffer.wrap(buf);
        while (p + 8 <= end) {
            int s = bb.getInt(p);
            if (s <= 0 || p + s > end) {
                break;
            }
            int tag = bb.getInt(p + 4);
            if (tag == ATOM_STCO) {
                int count = bb.getInt(p + 12);
                for (int i = 0; i < count; i++) {
                    int idx = p + 16 + i * 4;
                    if (idx + 4 <= end) {
                        int val = bb.getInt(idx);
                        bb.putInt(idx, val + delta);
                    }
                }
            } else if (tag == ATOM_CO64) {
                int count = bb.getInt(p + 12);
                for (int i = 0; i < count; i++) {
                    int idx = p + 16 + i * 8;
                    if (idx + 8 <= end) {
                        long val = bb.getLong(idx);
                        bb.putLong(idx, val + delta);
                    }
                }
            } else if (tag == ATOM_TRAK || tag == ATOM_MDIA || tag == ATOM_MINF
                    || tag == ATOM_STBL || tag == ATOM_EDTS) {
                updateChunkOffsets(buf, p + 8, p + s, delta);
            }
            p += s;
        }
    }

    @Nullable
    private static byte[] buildUdtaAtom(@Nullable byte[] imageBytes,
                                        @Nullable String title,
                                        @Nullable String artist,
                                        @Nullable String album) {
        ByteArrayOutputStream ilstItems = new ByteArrayOutputStream();
        try {
            if (title != null && !title.isEmpty()) {
                ilstItems.write(buildTextAtom(new byte[]{(byte) 0xA9, 'n', 'a', 'm'}, title));
            }
            if (artist != null && !artist.isEmpty()) {
                ilstItems.write(buildTextAtom(new byte[]{(byte) 0xA9, 'A', 'R', 'T'}, artist));
            }
            if (album != null && !album.isEmpty()) {
                ilstItems.write(buildTextAtom(new byte[]{(byte) 0xA9, 'a', 'l', 'b'}, album));
            }
            if (imageBytes != null && imageBytes.length > 0) {
                byte[] covrAtom = buildCoverAtom(imageBytes);
                if (covrAtom != null) {
                    ilstItems.write(covrAtom);
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "Error building ilst items", e);
            return null;
        }

        byte[] ilstPayload = ilstItems.toByteArray();
        if (ilstPayload.length == 0) {
            return null;
        }
        byte[] ilstAtom = buildAtom(new byte[]{'i', 'l', 's', 't'}, ilstPayload);

        ByteBuffer hdlr = ByteBuffer.allocate(33);
        hdlr.putInt(33);
        hdlr.put(new byte[]{'h', 'd', 'l', 'r'});
        hdlr.putInt(0);
        hdlr.putInt(0);
        hdlr.put(new byte[]{'m', 'd', 'i', 'r'});
        hdlr.put(new byte[]{'a', 'p', 'p', 'l'});
        hdlr.putInt(0);
        hdlr.putInt(0);
        hdlr.put((byte) 0);
        byte[] hdlrAtom = hdlr.array();

        ByteBuffer metaPayload = ByteBuffer.allocate(4 + hdlrAtom.length + ilstAtom.length);
        metaPayload.putInt(0);
        metaPayload.put(hdlrAtom);
        metaPayload.put(ilstAtom);

        byte[] metaAtom = buildAtom(new byte[]{'m', 'e', 't', 'a'}, metaPayload.array());
        return buildAtom(new byte[]{'u', 'd', 't', 'a'}, metaAtom);
    }

    @Nullable
    private static byte[] buildCoverAtom(byte[] imageBytes) {
        int type = 13;
        if (imageBytes.length >= 8 && imageBytes[0] == (byte) 0x89 && imageBytes[1] == (byte) 0x50
                && imageBytes[2] == (byte) 0x4E && imageBytes[3] == (byte) 0x47) {
            type = 14;
        } else if (!(imageBytes.length >= 2 && imageBytes[0] == (byte) 0xFF && imageBytes[1] == (byte) 0xD8)) {
            try {
                Bitmap bm = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.length);
                if (bm == null) {
                    return null;
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bm.compress(Bitmap.CompressFormat.JPEG, 90, baos);
                bm.recycle();
                imageBytes = baos.toByteArray();
                type = 13;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to decode cover image", t);
                return null;
            }
        }
        byte[] dataAtom = buildDataAtom(type, imageBytes);
        return buildAtom(new byte[]{'c', 'o', 'v', 'r'}, dataAtom);
    }

    private static byte[] buildTextAtom(byte[] tagBytes, String text) {
        byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
        byte[] dataAtom = buildDataAtom(1, textBytes);
        return buildAtom(tagBytes, dataAtom);
    }

    private static byte[] buildDataAtom(int dataType, byte[] data) {
        ByteBuffer buf = ByteBuffer.allocate(8 + data.length);
        buf.putInt(dataType);
        buf.putInt(0);
        buf.put(data);
        return buildAtom(new byte[]{'d', 'a', 't', 'a'}, buf.array());
    }

    private static byte[] buildAtom(byte[] tagBytes, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(8 + payload.length);
        buf.put(tagBytes);
        buf.put(payload);
        return buf.array();
    }
}
