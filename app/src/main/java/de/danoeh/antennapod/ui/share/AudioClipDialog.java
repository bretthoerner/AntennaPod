package de.danoeh.antennapod.ui.share;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.session.MediaController;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.google.android.material.slider.Slider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import de.danoeh.antennapod.R;
import de.danoeh.antennapod.playback.service.PlaybackController;
import de.danoeh.antennapod.databinding.AudioClipDialogBinding;
import de.danoeh.antennapod.model.MediaMetadataRetrieverCompat;
import de.danoeh.antennapod.model.feed.Feed;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.ui.common.Converter;
import de.danoeh.antennapod.ui.episodes.ImageResourceUtils;

public class AudioClipDialog extends BottomSheetDialogFragment {
    private static final String TAG = "AudioClipDialog";
    private static final String ARGUMENT_FEED_ITEM = "feedItem";
    private static final int WINDOW_BACK_SEC = 60;
    private static final int WINDOW_FORWARD_SEC = 15;
    private static final int WINDOW_INCREMENT_SEC = 60;

    private static final String ARGUMENT_FEED_ID = "feedId";
    private static final String ARGUMENT_FEED_TITLE = "feedTitle";
    private static final String ARGUMENT_FEED_AUTHOR = "feedAuthor";
    private static final String ARGUMENT_FEED_IMAGE_URL = "feedImageUrl";

    private AudioClipDialogBinding viewBinding;
    private MediaPlayer mediaPlayer;
    private Handler previewHandler = new Handler(Looper.getMainLooper());
    private Runnable previewRunnable;
    private boolean isPreviewPlaying = false;
    private boolean isScrubbingPreview = false;
    private boolean isExporting = false;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private int totalDurationSec = 0;
    private int currentWindowStartSec = 0;
    private int currentWindowEndSec = 0;
    private long previewPositionMs = 0;
    private long currentClipStartMs = 0;
    private long currentClipEndMs = 0;

    public AudioClipDialog() {
        // Empty constructor required for DialogFragment
    }

    public static AudioClipDialog newInstance(FeedItem item) {
        Bundle arguments = new Bundle();
        arguments.putSerializable(ARGUMENT_FEED_ITEM, item);
        if (item != null) {
            arguments.putLong(ARGUMENT_FEED_ID, item.getFeedId());
            if (item.getFeed() != null) {
                arguments.putString(ARGUMENT_FEED_TITLE, item.getFeed().getTitle());
                arguments.putString(ARGUMENT_FEED_AUTHOR, item.getFeed().getAuthor());
                arguments.putString(ARGUMENT_FEED_IMAGE_URL, item.getFeed().getImageUrl());
            }
        }
        AudioClipDialog dialog = new AudioClipDialog();
        dialog.setArguments(arguments);
        return dialog;
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        if (getArguments() == null) {
            return null;
        }
        FeedItem item = (FeedItem) getArguments().getSerializable(ARGUMENT_FEED_ITEM);
        if (item == null || item.getMedia() == null) {
            return null;
        }

        viewBinding = AudioClipDialogBinding.inflate(inflater, container, false);
        viewBinding.txtvEpisodeTitle.setText(item.getTitle());

        FeedMedia media = item.getMedia();
        int durationMs = media.getDuration();
        if (durationMs <= 0 && media.getLocalFileUrl() != null) {
            try (MediaMetadataRetrieverCompat retriever = new MediaMetadataRetrieverCompat()) {
                retriever.setDataSource(media.getLocalFileUrl());
                String durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (durStr != null) {
                    durationMs = Integer.parseInt(durStr);
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to retrieve duration via MediaMetadataRetriever", e);
            }
        }
        if (durationMs <= 0) {
            durationMs = 300000; // Fallback 5 minutes
        }

        totalDurationSec = Math.max(1, durationMs / 1000);
        int currentSec = Math.max(0, media.getPosition() / 1000);

        currentWindowStartSec = Math.max(0, currentSec - WINDOW_BACK_SEC);
        currentWindowEndSec = Math.min(totalDurationSec, currentSec + WINDOW_FORWARD_SEC);
        if (currentWindowEndSec <= currentWindowStartSec) {
            currentWindowEndSec = Math.min(totalDurationSec, currentWindowStartSec + 1);
        }
        if (currentWindowStartSec == 0 && currentWindowEndSec == totalDurationSec) {
            viewBinding.layoutWindowControls.setVisibility(View.GONE);
        } else {
            viewBinding.layoutWindowControls.setVisibility(View.VISIBLE);
        }

        int startSec = Math.max(currentWindowStartSec, currentSec - 30);
        int endSec = Math.min(currentWindowEndSec, currentSec);
        if (endSec <= startSec) {
            endSec = Math.min(currentWindowEndSec, startSec + 30);
        }
        if (endSec <= startSec) {
            endSec = Math.min(currentWindowEndSec, startSec + 1);
        }

        viewBinding.rangeSlider.setStepSize(1f);
        viewBinding.rangeSlider.setMinSeparationValue(1f);
        viewBinding.rangeSlider.setLabelFormatter(value ->
                Converter.getDurationStringLong((int) (value * 1000)));

        viewBinding.previewProgress.setLabelFormatter(value ->
                Converter.getDurationStringLong((int) (currentClipStartMs + value)));

        previewPositionMs = startSec * 1000L;
        updateSliderAndWindow(currentWindowStartSec, currentWindowEndSec, startSec, endSec);

        viewBinding.previewProgress.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override
            public void onStartTrackingTouch(@NonNull Slider slider) {
                isScrubbingPreview = true;
            }

            @Override
            public void onStopTrackingTouch(@NonNull Slider slider) {
                isScrubbingPreview = false;
                previewPositionMs = currentClipStartMs + (long) slider.getValue();
                if (mediaPlayer != null && isPreviewPlaying) {
                    try {
                        mediaPlayer.seekTo((int) previewPositionMs);
                    } catch (Exception e) {
                        Log.e(TAG, "Error seeking preview player", e);
                    }
                }
                updatePreviewProgress(previewPositionMs, currentClipStartMs, currentClipEndMs);
            }
        });

        viewBinding.previewProgress.addOnChangeListener((slider, value, fromUser) -> {
            if (fromUser) {
                previewPositionMs = currentClipStartMs + (long) value;
                updatePreviewProgressText(previewPositionMs, currentClipStartMs, currentClipEndMs);
            }
        });

        viewBinding.btnWindowPrev.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            int newStart = Math.max(0, currentWindowStartSec - WINDOW_INCREMENT_SEC);
            shiftWindow(newStart, currentWindowEndSec);
        });

        viewBinding.btnWindowNext.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            int newEnd = Math.min(totalDurationSec, currentWindowEndSec + WINDOW_INCREMENT_SEC);
            shiftWindow(currentWindowStartSec, newEnd);
        });

        viewBinding.btnStartMinus.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            List<Float> values = viewBinding.rangeSlider.getValues();
            int curStart = Math.round(values.get(0));
            int curEnd = Math.round(values.get(1));
            int newStart = Math.max(currentWindowStartSec, curStart - 1);
            if (newStart < curEnd) {
                viewBinding.rangeSlider.setValues((float) newStart, (float) curEnd);
            }
        });

        viewBinding.btnStartPlus.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            List<Float> values = viewBinding.rangeSlider.getValues();
            int curStart = Math.round(values.get(0));
            int curEnd = Math.round(values.get(1));
            int newStart = Math.min(curEnd - 1, curStart + 1);
            if (newStart < curEnd) {
                viewBinding.rangeSlider.setValues((float) newStart, (float) curEnd);
            }
        });

        viewBinding.btnEndMinus.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            List<Float> values = viewBinding.rangeSlider.getValues();
            int curStart = Math.round(values.get(0));
            int curEnd = Math.round(values.get(1));
            int newEnd = Math.max(curStart + 1, curEnd - 1);
            if (newEnd > curStart) {
                viewBinding.rangeSlider.setValues((float) curStart, (float) newEnd);
            }
        });

        viewBinding.btnEndPlus.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            List<Float> values = viewBinding.rangeSlider.getValues();
            int curStart = Math.round(values.get(0));
            int curEnd = Math.round(values.get(1));
            int newEnd = Math.min(currentWindowEndSec, curEnd + 1);
            if (newEnd > curStart) {
                viewBinding.rangeSlider.setValues((float) curStart, (float) newEnd);
            }
        });

        viewBinding.rangeSlider.addOnChangeListener((slider, value, fromUser) -> {
            List<Float> values = slider.getValues();
            long curStartMs = (long) (values.get(0) * 1000);
            long curEndMs = (long) (values.get(1) * 1000);
            updateTimeLabels(curStartMs, curEndMs);
            if (isPreviewPlaying) {
                stopPreview();
            }
        });

        viewBinding.btnPreview.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            } else {
                List<Float> values = viewBinding.rangeSlider.getValues();
                long curStartMs = (long) (values.get(0) * 1000);
                long curEndMs = (long) (values.get(1) * 1000);
                startPreview(media.getLocalFileUrl(), curStartMs, curEndMs);
            }
        });

        viewBinding.btnCancel.setOnClickListener(v -> dismiss());

        viewBinding.btnExport.setOnClickListener(v -> {
            if (isPreviewPlaying) {
                stopPreview();
            }
            List<Float> values = viewBinding.rangeSlider.getValues();
            long curStartMs = (long) (values.get(0) * 1000);
            long curEndMs = (long) (values.get(1) * 1000);
            exportClip(media.getLocalFileUrl(), curStartMs, curEndMs);
        });

        return viewBinding.getRoot();
    }

    private void updateTimeLabels(long startMs, long endMs) {
        if (viewBinding == null) {
            return;
        }
        currentClipStartMs = startMs;
        currentClipEndMs = endMs;
        previewPositionMs = Math.max(startMs, Math.min(endMs, previewPositionMs));
        viewBinding.txtvStartTime.setText(getString(R.string.audio_clip_start_time,
                Converter.getDurationStringLong((int) startMs)));
        viewBinding.txtvEndTime.setText(getString(R.string.audio_clip_end_time,
                Converter.getDurationStringLong((int) endMs)));
        viewBinding.txtvDuration.setText(getString(R.string.audio_clip_duration,
                Converter.getDurationStringLong((int) (endMs - startMs))));
        updatePreviewProgress(previewPositionMs, startMs, endMs);
        updateTweakButtonStates();
    }

    private void updateTweakButtonStates() {
        if (viewBinding == null) {
            return;
        }
        if (isExporting) {
            viewBinding.btnStartMinus.setEnabled(false);
            viewBinding.btnStartPlus.setEnabled(false);
            viewBinding.btnEndMinus.setEnabled(false);
            viewBinding.btnEndPlus.setEnabled(false);
            return;
        }
        List<Float> values = viewBinding.rangeSlider.getValues();
        int curStart = Math.round(values.get(0));
        int curEnd = Math.round(values.get(1));
        viewBinding.btnStartMinus.setEnabled(curStart > currentWindowStartSec);
        viewBinding.btnStartPlus.setEnabled(curStart < curEnd - 1);
        viewBinding.btnEndMinus.setEnabled(curEnd > curStart + 1);
        viewBinding.btnEndPlus.setEnabled(curEnd < currentWindowEndSec);
    }

    private void startPreview(String filePath, long startMs, long endMs) {
        if (filePath == null) {
            return;
        }
        try {
            stopPreview();
            if (previewPositionMs < startMs || previewPositionMs >= endMs) {
                previewPositionMs = startMs;
            }
            final long playFromMs = previewPositionMs;
            PlaybackController.bindToMedia3Service(getContext(), MediaController::pause);
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setDataSource(filePath);
            mediaPlayer.prepare();
            mediaPlayer.seekTo((int) playFromMs);
            mediaPlayer.start();
            isPreviewPlaying = true;
            viewBinding.btnPreview.setIconResource(R.drawable.ic_pause);
            updatePreviewProgress(playFromMs, startMs, endMs);

            previewRunnable = new Runnable() {
                @Override
                public void run() {
                    if (mediaPlayer != null && isPreviewPlaying) {
                        try {
                            if (!isScrubbingPreview) {
                                int currentPos = mediaPlayer.getCurrentPosition();
                                if (currentPos >= endMs || !mediaPlayer.isPlaying()) {
                                    previewPositionMs = startMs;
                                    stopPreview();
                                    return;
                                } else {
                                    previewPositionMs = currentPos;
                                    updatePreviewProgress(currentPos, startMs, endMs);
                                }
                            }
                            previewHandler.postDelayed(this, 100);
                        } catch (Exception e) {
                            Log.e(TAG, "Error checking preview position", e);
                            stopPreview();
                        }
                    }
                }
            };
            previewHandler.post(previewRunnable);
        } catch (Exception e) {
            Log.e(TAG, "Error starting preview", e);
            stopPreview();
        }
    }

    private void updatePreviewProgress(long currentMs, long startMs, long endMs) {
        if (viewBinding == null) {
            return;
        }
        long totalMs = Math.max(1L, endMs - startMs);
        long elapsedMs = Math.max(0L, Math.min(totalMs, currentMs - startMs));
        if (!isScrubbingPreview) {
            float maxVal = Math.max(1f, (float) totalMs);
            float clampedVal = Math.min(maxVal, (float) elapsedMs);
            viewBinding.previewProgress.setValueFrom(0f);
            viewBinding.previewProgress.setValueTo(Math.max(viewBinding.previewProgress.getValueTo(), maxVal));
            viewBinding.previewProgress.setValue(clampedVal);
            viewBinding.previewProgress.setValueTo(maxVal);
        }
        updatePreviewProgressText(currentMs, startMs, endMs);
    }

    private void updatePreviewProgressText(long currentMs, long startMs, long endMs) {
        if (viewBinding == null) {
            return;
        }
        int totalMs = Math.max(1, (int) (endMs - startMs));
        int elapsedMs = Math.max(0, Math.min(totalMs, (int) (currentMs - startMs)));
        int remainingMs = Math.max(0, totalMs - elapsedMs);
        viewBinding.txtvPreviewProgress.setText(getString(R.string.audio_clip_preview_progress,
                Converter.getDurationStringLong(elapsedMs),
                Converter.getDurationStringLong(totalMs),
                Converter.getDurationStringLong(remainingMs)));
    }

    private void stopPreview() {
        isPreviewPlaying = false;
        isScrubbingPreview = false;
        if (previewRunnable != null) {
            previewHandler.removeCallbacks(previewRunnable);
            previewRunnable = null;
        }
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) {
                    mediaPlayer.stop();
                }
                mediaPlayer.release();
            } catch (Exception e) {
                Log.e(TAG, "Error stopping media player", e);
            }
            mediaPlayer = null;
        }
        if (viewBinding != null) {
            viewBinding.btnPreview.setIconResource(R.drawable.ic_play_24dp);
            updatePreviewProgress(previewPositionMs, currentClipStartMs, currentClipEndMs);
        }
    }

    private void exportClip(String inputPath, long startMs, long endMs) {
        if (getContext() == null || inputPath == null) {
            return;
        }
        setExportUiState(true);

        Context appContext = getContext().getApplicationContext();
        Bundle args = getArguments();
        long feedIdArg = args != null ? args.getLong(ARGUMENT_FEED_ID, 0) : 0;
        String feedTitleArg = args != null ? args.getString(ARGUMENT_FEED_TITLE) : null;
        String feedAuthorArg = args != null ? args.getString(ARGUMENT_FEED_AUTHOR) : null;
        String feedImageUrlArg = args != null ? args.getString(ARGUMENT_FEED_IMAGE_URL) : null;
        FeedItem item = args != null ? (FeedItem) args.getSerializable(ARGUMENT_FEED_ITEM) : null;
        File cacheDir = getContext().getCacheDir();
        boolean exportAsVideo = viewBinding.toggleExportFormat.getCheckedButtonId() == R.id.btnFormatVideo;
        String initialTitle = item != null ? item.getTitle() : null;
        String initialAlbum = (item != null && item.getFeed() != null) ? item.getFeed().getTitle() : feedTitleArg;
        String clipFileName = MediaClipUtils.buildClipFileName(
                initialAlbum, initialTitle, exportAsVideo ? "mp4" : "m4a");
        File outputFile = new File(cacheDir, clipFileName);

        executor.execute(() -> {
            String shareTitle = initialTitle;
            String artist = feedAuthorArg;
            String album = initialAlbum;
            byte[] imageBytes = null;

            if (item != null) {
                FeedItem exportItem = item;
                if (exportItem.getFeed() == null && exportItem.getId() > 0) {
                    FeedItem dbItem = DBReader.getFeedItem(exportItem.getId());
                    if (dbItem != null) {
                        exportItem = dbItem;
                    }
                }
                if (exportItem.getFeed() == null) {
                    long feedId = exportItem.getFeedId() > 0 ? exportItem.getFeedId() : feedIdArg;
                    if (feedId > 0) {
                        Feed feed = DBReader.getFeed(feedId, false, 0, 1);
                        if (feed != null) {
                            exportItem.setFeed(feed);
                        }
                    }
                }
                String fallbackImageUrl = feedImageUrlArg;
                if (fallbackImageUrl == null && exportItem.getFeed() != null) {
                    fallbackImageUrl = exportItem.getFeed().getImageUrl();
                }
                imageBytes = loadEpisodeImage(appContext, exportItem, inputPath, fallbackImageUrl);
                shareTitle = exportItem.getTitle();
                if (exportItem.getFeed() != null) {
                    artist = exportItem.getFeed().getAuthor();
                    album = exportItem.getFeed().getTitle();
                }
            }

            boolean success = exportAsVideo
                    ? MediaClipUtils.createVideoClip(inputPath, outputFile.getAbsolutePath(),
                            startMs, endMs, imageBytes, shareTitle, album)
                    : MediaClipUtils.cropAudioFile(inputPath, outputFile.getAbsolutePath(), startMs, endMs);

            if (success && outputFile.exists() && item != null) {
                boolean embedded = MediaClipUtils.embedMetadata(outputFile, imageBytes, shareTitle, artist, album);
                if (!embedded) {
                    Log.w(TAG, "Failed to embed metadata into exported clip");
                }
            }
            String finalShareTitle = shareTitle;
            if (getActivity() != null) {
                getActivity().runOnUiThread(() -> {
                    if (!isAdded() || viewBinding == null) {
                        return;
                    }
                    setExportUiState(false);
                    if (success && outputFile.exists()) {
                        Context context = getContext();
                        dismiss();
                        if (context != null) {
                            if (exportAsVideo) {
                                ShareUtils.shareVideoClipFile(context, outputFile, finalShareTitle);
                            } else {
                                ShareUtils.shareAudioClipFile(context, outputFile, finalShareTitle);
                            }
                        }
                    } else {
                        Toast.makeText(getContext(), R.string.audio_clip_error, Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    @Nullable
    private byte[] loadEpisodeImage(Context context, FeedItem item, String localAudioPath,
                                    @Nullable String fallbackImageUrl) {
        String imageLocation = ImageResourceUtils.getEpisodeListImageLocation(item);
        String fallbackLocation = ImageResourceUtils.getFallbackImageLocation(item);
        if (imageLocation == null) {
            imageLocation = fallbackLocation;
            fallbackLocation = null;
        }
        if (imageLocation == null) {
            imageLocation = fallbackImageUrl;
        }
        if (imageLocation != null) {
            try {
                RequestBuilder<Bitmap> request = Glide.with(context)
                        .asBitmap()
                        .load(imageLocation);
                if (fallbackLocation != null) {
                    request = request.error(Glide.with(context)
                            .asBitmap()
                            .load(fallbackLocation));
                }
                Bitmap bitmap = request.submit(1024, 1024).get(5, TimeUnit.SECONDS);
                if (bitmap != null) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos);
                    return baos.toByteArray();
                }
            } catch (Exception e) {
                Log.d(TAG, "Failed to load image via Glide", e);
            }
        }
        if (localAudioPath != null) {
            try (MediaMetadataRetrieverCompat retriever = new MediaMetadataRetrieverCompat()) {
                retriever.setDataSource(localAudioPath);
                byte[] pic = retriever.getEmbeddedPicture();
                if (pic != null) {
                    return pic;
                }
            } catch (Exception e) {
                Log.d(TAG, "Failed to get embedded picture", e);
            }
        }
        return null;
    }

    private void setExportUiState(boolean exporting) {
        if (viewBinding == null) {
            return;
        }
        isExporting = exporting;
        viewBinding.progressBar.setVisibility(exporting ? View.VISIBLE : View.GONE);
        viewBinding.btnExport.setEnabled(!exporting);
        viewBinding.btnExport.setText(exporting ? R.string.audio_clip_exporting : R.string.audio_clip_export);
        viewBinding.btnPreview.setEnabled(!exporting);
        viewBinding.btnCancel.setEnabled(!exporting);
        viewBinding.rangeSlider.setEnabled(!exporting);
        viewBinding.previewProgress.setEnabled(!exporting);
        viewBinding.toggleExportFormat.setEnabled(!exporting);
        viewBinding.btnFormatAudio.setEnabled(!exporting);
        viewBinding.btnFormatVideo.setEnabled(!exporting);
        viewBinding.btnWindowPrev.setEnabled(!exporting && currentWindowStartSec > 0);
        viewBinding.btnWindowNext.setEnabled(!exporting && currentWindowEndSec < totalDurationSec);
        updateTweakButtonStates();
    }

    private void shiftWindow(int newStart, int newEnd) {
        if (viewBinding == null) {
            return;
        }
        List<Float> values = viewBinding.rangeSlider.getValues();
        int curStart = Math.round(values.get(0));
        int curEnd = Math.round(values.get(1));
        int curDuration = Math.max(1, curEnd - curStart);

        if (curStart < newStart) {
            curStart = newStart;
            curEnd = Math.min(newEnd, curStart + curDuration);
        } else if (curEnd > newEnd) {
            curEnd = newEnd;
            curStart = Math.max(newStart, curEnd - curDuration);
        }
        updateSliderAndWindow(newStart, newEnd, curStart, curEnd);
    }

    private void updateSliderAndWindow(int winStart, int winEnd, int startSec, int endSec) {
        if (viewBinding == null) {
            return;
        }
        currentWindowStartSec = winStart;
        currentWindowEndSec = winEnd;

        float minBound = Math.min(viewBinding.rangeSlider.getValueFrom(), winStart);
        float maxBound = Math.max(viewBinding.rangeSlider.getValueTo(), winEnd);
        viewBinding.rangeSlider.setValueFrom(minBound);
        viewBinding.rangeSlider.setValueTo(maxBound);
        viewBinding.rangeSlider.setValues((float) startSec, (float) endSec);
        viewBinding.rangeSlider.setValueFrom((float) winStart);
        viewBinding.rangeSlider.setValueTo((float) winEnd);

        updateWindowRangeLabel();
        updateTimeLabels(startSec * 1000L, endSec * 1000L);
    }

    private void updateWindowRangeLabel() {
        if (viewBinding == null) {
            return;
        }
        viewBinding.txtvWindowRange.setText(getString(R.string.audio_clip_window_range,
                Converter.getDurationStringLong(currentWindowStartSec * 1000),
                Converter.getDurationStringLong(currentWindowEndSec * 1000)));
        viewBinding.btnWindowPrev.setEnabled(currentWindowStartSec > 0);
        viewBinding.btnWindowNext.setEnabled(currentWindowEndSec < totalDurationSec);
    }

    @Override
    public void onStop() {
        stopPreview();
        super.onStop();
    }

    @Override
    public void onDestroyView() {
        stopPreview();
        viewBinding = null;
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        executor.shutdown();
        super.onDestroy();
    }
}
