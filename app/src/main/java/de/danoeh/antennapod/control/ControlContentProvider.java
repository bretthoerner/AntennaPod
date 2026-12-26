package de.danoeh.antennapod.control;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.danoeh.antennapod.model.download.DownloadRequest;
import de.danoeh.antennapod.model.feed.Feed;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedItemFilter;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.model.feed.SortOrder;
import de.danoeh.antennapod.net.download.service.feed.remote.DefaultDownloaderFactory;
import de.danoeh.antennapod.net.download.service.feed.remote.Downloader;
import de.danoeh.antennapod.net.download.service.feed.remote.FeedParserTask;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadRequestBuilder;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadRequestCreator;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterface;
import de.danoeh.antennapod.net.download.serviceinterface.FeedUpdateManager;
import de.danoeh.antennapod.parser.feed.FeedHandlerResult;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.database.DBWriter;
import de.danoeh.antennapod.storage.database.FeedDatabaseWriter;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class ControlContentProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        enforceCaller();
        Context context = getContext();
        if (context == null) {
            return error("Provider context unavailable");
        }
        Bundle args = extras != null ? extras : new Bundle();
        try {
            return dispatch(context, method, args);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return error(msg);
        }
    }

    private void enforceCaller() {
        int uid = Binder.getCallingUid();
        if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) {
            throw new SecurityException("Control provider is restricted to adb shell");
        }
    }

    private Bundle dispatch(Context context, String method, Bundle args) throws Exception {
        switch (method) {
            case "list_feeds":
                return listFeeds(args);
            case "list_episodes":
                return listEpisodes(args);
            case "list_downloads":
                return listDownloads(args);
            case "list_queue":
                return listQueue();
            case "subscribe":
                return subscribe(context, args);
            case "unsubscribe":
                return unsubscribe(context, args);
            case "set_feed_state":
                return setFeedState(context, args);
            case "refresh":
                return refresh(context, args);
            case "download_episode":
                return downloadEpisode(context, args);
            case "delete_download":
                return deleteDownload(context, args);
            case "queue_add":
                return queueAdd(context, args);
            case "queue_remove":
                return queueRemove(context, args);
            case "set_played":
                return setPlayed(args);
            default:
                return error("Unknown method: " + method);
        }
    }

    private Bundle listFeeds(Bundle args) throws JSONException {
        String stateFilter = args.getString("state", "all").toLowerCase(Locale.ROOT);
        Integer targetState = parseFeedStateOptional(stateFilter);
        List<Feed> feeds = DBReader.getFeedList();
        JSONArray array = new JSONArray();
        for (Feed feed : feeds) {
            if (targetState != null && feed.getState() != targetState) {
                continue;
            }
            array.put(feedToJson(feed));
        }
        return ok(array);
    }

    private Bundle listEpisodes(Bundle args) throws JSONException {
        Long feedId = getOptionalLong(args, "feed_id");
        boolean downloadedOnly = getOptionalBoolean(args, "downloaded", false);
        boolean unplayedOnly = getOptionalBoolean(args, "unplayed", false);
        String search = args.getString("search", "").trim().toLowerCase(Locale.ROOT);
        int offset = getOptionalInt(args, "offset", 0);
        int limit = getOptionalInt(args, "limit", 50);

        List<String> properties = new ArrayList<>();
        if (downloadedOnly) {
            properties.add(FeedItemFilter.DOWNLOADED);
        }
        if (unplayedOnly) {
            properties.add(FeedItemFilter.UNPLAYED);
        }
        FeedItemFilter filter = properties.isEmpty()
                ? FeedItemFilter.unfiltered()
                : new FeedItemFilter(properties.toArray(new String[0]));

        List<FeedItem> items;
        if (feedId != null) {
            Feed feed = DBReader.getFeed(feedId, false, 0, 0);
            if (feed == null) {
                return error("Feed not found: " + feedId);
            }
            items = search.isEmpty()
                    ? DBReader.getFeedItemList(feed, filter, SortOrder.DATE_NEW_OLD, offset, limit)
                    : DBReader.getFeedItemList(feed, filter, SortOrder.DATE_NEW_OLD, 0, Integer.MAX_VALUE);
        } else {
            items = search.isEmpty()
                    ? DBReader.getEpisodes(offset, limit, filter, SortOrder.DATE_NEW_OLD)
                    : DBReader.getEpisodes(0, Integer.MAX_VALUE, filter, SortOrder.DATE_NEW_OLD);
        }

        JSONArray array = new JSONArray();
        int skipped = 0;
        for (FeedItem item : items) {
            if (!search.isEmpty()) {
                String title = item.getTitle() != null ? item.getTitle().toLowerCase(Locale.ROOT) : "";
                String feedTitle = item.getFeed() != null && item.getFeed().getTitle() != null
                        ? item.getFeed().getTitle().toLowerCase(Locale.ROOT)
                        : "";
                if (!title.contains(search) && !feedTitle.contains(search)) {
                    continue;
                }
                if (skipped < offset) {
                    skipped++;
                    continue;
                }
                if (array.length() >= limit) {
                    break;
                }
            }
            array.put(itemToJson(item));
        }
        return ok(array);
    }

    private Bundle listDownloads(Bundle args) throws JSONException {
        Long feedId = getOptionalLong(args, "feed_id");
        int offset = getOptionalInt(args, "offset", 0);
        int limit = getOptionalInt(args, "limit", 200);
        FeedItemFilter filter = new FeedItemFilter(FeedItemFilter.DOWNLOADED);

        List<FeedItem> items;
        if (feedId != null) {
            Feed feed = DBReader.getFeed(feedId, false, 0, 0);
            if (feed == null) {
                return error("Feed not found: " + feedId);
            }
            items = DBReader.getFeedItemList(feed, filter, SortOrder.DATE_NEW_OLD, offset, limit);
        } else {
            items = DBReader.getEpisodes(offset, limit, filter, SortOrder.DATE_NEW_OLD);
        }

        JSONArray array = new JSONArray();
        for (FeedItem item : items) {
            array.put(itemToJson(item));
        }
        return ok(array);
    }

    private Bundle listQueue() throws JSONException {
        List<FeedItem> queue = DBReader.getQueue();
        JSONArray array = new JSONArray();
        for (int i = 0; i < queue.size(); i++) {
            JSONObject obj = itemToJson(queue.get(i));
            obj.put("queue_position", i);
            array.put(obj);
        }
        return ok(array);
    }

    private Bundle subscribe(Context context, Bundle args) throws Exception {
        String url = args.getString("url");
        if (url == null || url.trim().isEmpty()) {
            return error("Missing required argument: url");
        }
        String trimmedUrl = url.trim();

        Feed feed = new Feed(trimmedUrl, null);
        feed.setState(Feed.STATE_SUBSCRIBED);
        DownloadRequestBuilder builder = DownloadRequestCreator.create(feed);
        builder.setForce(true);
        DownloadRequest request = builder.build();
        Downloader downloader = new DefaultDownloaderFactory().create(request);
        if (downloader == null) {
            return error("Unable to create downloader for url: " + trimmedUrl);
        }
        downloader.call();
        if (!downloader.getResult().isSuccessful()) {
            return error("Download failed: " + downloader.getResult().getReasonDetailed());
        }

        FeedParserTask parserTask = new FeedParserTask(request);
        FeedHandlerResult handlerResult = parserTask.call();
        if (!parserTask.isSuccessful() || handlerResult == null) {
            String reason = parserTask.getDownloadStatus() != null
                    ? parserTask.getDownloadStatus().getReasonDetailed()
                    : "parse error";
            return error("Feed parse failed: " + reason);
        }

        Feed parsedFeed = handlerResult.feed;
        parsedFeed.setState(Feed.STATE_SUBSCRIBED);
        parsedFeed.setLastRefreshAttempt(System.currentTimeMillis());
        Feed savedFeed = FeedDatabaseWriter.updateFeed(context, parsedFeed, false);
        if (savedFeed == null) {
            return error("Failed to save feed");
        }
        if (savedFeed.getState() != Feed.STATE_SUBSCRIBED) {
            DBWriter.setFeedState(context, savedFeed, Feed.STATE_SUBSCRIBED).get();
        }
        Feed fullFeed = DBReader.getFeed(savedFeed.getId(), false, 0, 0);
        if (fullFeed != null && fullFeed.getPreferences() != null) {
            fullFeed.getPreferences().setKeepUpdated(true);
            DBWriter.setFeedPreferences(fullFeed.getPreferences()).get();
        }
        return ok(feedToJson(fullFeed != null ? fullFeed : savedFeed));
    }

    private Bundle unsubscribe(Context context, Bundle args) throws Exception {
        Feed feed = resolveFeed(args);
        if (feed == null) {
            return error("Feed not found (provide id or url)");
        }
        JSONObject result = feedToJson(feed);
        DBWriter.deleteFeed(context, feed.getId()).get();
        return ok(result);
    }

    private Bundle setFeedState(Context context, Bundle args) throws Exception {
        Feed feed = resolveFeed(args);
        if (feed == null) {
            return error("Feed not found (provide id or url)");
        }
        String stateArg = args.getString("state");
        if (stateArg == null || stateArg.trim().isEmpty()) {
            return error("Missing required argument: state (subscribed|not_subscribed|archived)");
        }
        int newState = parseFeedStateRequired(stateArg.trim().toLowerCase(Locale.ROOT));
        DBWriter.setFeedState(context, feed, newState).get();
        Feed updated = DBReader.getFeed(feed.getId(), false, 0, 0);
        return ok(feedToJson(updated != null ? updated : feed));
    }

    private Bundle refresh(Context context, Bundle args) throws Exception {
        Long feedId = getOptionalLong(args, "id");
        if (feedId != null) {
            Feed feed = DBReader.getFeed(feedId, false, 0, 0);
            if (feed == null) {
                return error("Feed not found: " + feedId);
            }
            FeedUpdateManager.getInstance().runOnce(context, feed);
            JSONObject obj = new JSONObject();
            obj.put("refreshed", "feed");
            obj.put("id", feedId);
            return ok(obj);
        }
        FeedUpdateManager.getInstance().runOnce(context);
        JSONObject obj = new JSONObject();
        obj.put("refreshed", "all");
        return ok(obj);
    }

    private Bundle downloadEpisode(Context context, Bundle args) throws Exception {
        Long itemId = getOptionalLong(args, "id");
        if (itemId == null) {
            return error("Missing required argument: id");
        }
        FeedItem item = DBReader.getFeedItem(itemId);
        if (item == null) {
            return error("Episode not found: " + itemId);
        }
        if (item.getMedia() == null) {
            return error("Episode has no media: " + itemId);
        }
        boolean ignoreConstraints = getOptionalBoolean(args, "ignore_constraints", true);
        DownloadServiceInterface.get().downloadNow(context, item, ignoreConstraints);
        return ok(itemToJson(item));
    }

    private Bundle deleteDownload(Context context, Bundle args) throws Exception {
        Long itemId = getOptionalLong(args, "id");
        if (itemId == null) {
            return error("Missing required argument: id");
        }
        FeedItem item = DBReader.getFeedItem(itemId);
        if (item == null) {
            return error("Episode not found: " + itemId);
        }
        if (item.getMedia() == null) {
            return error("Episode has no media: " + itemId);
        }
        DBWriter.deleteFeedMediaOfItem(context, item.getMedia()).get();
        FeedItem updated = DBReader.getFeedItem(itemId);
        return ok(itemToJson(updated != null ? updated : item));
    }

    private Bundle queueAdd(Context context, Bundle args) throws Exception {
        Long itemId = getOptionalLong(args, "id");
        if (itemId == null) {
            return error("Missing required argument: id");
        }
        FeedItem item = DBReader.getFeedItem(itemId);
        if (item == null) {
            return error("Episode not found: " + itemId);
        }
        if (args.containsKey("position")) {
            int position = getOptionalInt(args, "position", 0);
            DBWriter.addQueueItemAt(context, itemId, position).get();
        } else {
            DBWriter.addQueueItem(context, item).get();
        }
        return ok(itemToJson(item));
    }

    private Bundle queueRemove(Context context, Bundle args) throws Exception {
        Long itemId = getOptionalLong(args, "id");
        if (itemId == null) {
            return error("Missing required argument: id");
        }
        FeedItem item = DBReader.getFeedItem(itemId);
        if (item == null) {
            return error("Episode not found: " + itemId);
        }
        DBWriter.removeQueueItem(context, false, item).get();
        return ok(itemToJson(item));
    }

    private Bundle setPlayed(Bundle args) throws Exception {
        Long itemId = getOptionalLong(args, "id");
        if (itemId == null) {
            return error("Missing required argument: id");
        }
        FeedItem item = DBReader.getFeedItem(itemId);
        if (item == null) {
            return error("Episode not found: " + itemId);
        }
        if (!args.containsKey("played")) {
            return error("Missing required argument: played (true|false|played|unplayed|new)");
        }
        int state = parsePlayedState(args.get("played"));
        boolean resetPosition = getOptionalBoolean(args, "reset_position", false);
        DBWriter.markItemsPlayed(state, resetPosition, Collections.singletonList(item)).get();
        FeedItem updated = DBReader.getFeedItem(itemId);
        return ok(itemToJson(updated != null ? updated : item));
    }

    @Nullable
    private Feed resolveFeed(Bundle args) {
        Long id = getOptionalLong(args, "id");
        if (id != null) {
            return DBReader.getFeed(id, false, 0, 0);
        }
        String url = args.getString("url");
        if (url != null && !url.trim().isEmpty()) {
            String trimmed = url.trim();
            for (Feed feed : DBReader.getFeedList()) {
                if (trimmed.equals(feed.getDownloadUrl())) {
                    return feed;
                }
            }
        }
        return null;
    }

    private JSONObject feedToJson(Feed feed) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", feed.getId());
        obj.put("title", feed.getTitle());
        obj.put("url", feed.getDownloadUrl());
        obj.put("state", feedStateName(feed.getState()));
        obj.put("last_refresh_attempt", feed.getLastRefreshAttempt());
        obj.put("auto_download", feed.getPreferences() != null
                ? feed.getPreferences().getAutoDownload().name().toLowerCase(Locale.ROOT)
                : "global");
        obj.put("keep_updated", feed.getPreferences() != null && feed.getPreferences().getKeepUpdated());
        obj.put("episode_count", DBReader.getFeedItemList(
                feed, FeedItemFilter.unfiltered(), SortOrder.DATE_NEW_OLD, 0, Integer.MAX_VALUE).size());
        return obj;
    }

    private JSONObject itemToJson(FeedItem item) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("id", item.getId());
        obj.put("feed_id", item.getFeedId());
        if (item.getFeed() != null) {
            obj.put("feed_title", item.getFeed().getTitle());
        }
        obj.put("title", item.getTitle());
        obj.put("pub_date", item.getPubDate() != null ? item.getPubDate().getTime() : 0);
        obj.put("played_state", item.isNew() ? "new" : (item.isPlayed() ? "played" : "unplayed"));
        FeedMedia media = item.getMedia();
        if (media != null) {
            obj.put("downloaded", media.isDownloaded());
            obj.put("duration_ms", media.getDuration());
            obj.put("position_ms", media.getPosition());
            obj.put("size_bytes", media.getSize());
            obj.put("download_url", media.getDownloadUrl());
            obj.put("local_file_url", media.getLocalFileUrl());
            if (media.isDownloaded() && media.getLocalFileUrl() != null) {
                File file = new File(media.getLocalFileUrl());
                obj.put("file_exists", file.exists());
                if (file.exists()) {
                    obj.put("file_size_bytes", file.length());
                }
            }
        } else {
            obj.put("downloaded", false);
        }
        return obj;
    }

    @Nullable
    private Integer parseFeedStateOptional(String value) {
        if ("all".equals(value)) {
            return null;
        }
        return parseFeedStateRequired(value);
    }

    private int parseFeedStateRequired(String value) {
        switch (value) {
            case "subscribed":
                return Feed.STATE_SUBSCRIBED;
            case "not_subscribed":
                return Feed.STATE_NOT_SUBSCRIBED;
            case "archived":
                return Feed.STATE_ARCHIVED;
            default:
                throw new IllegalArgumentException("Invalid state: " + value);
        }
    }

    private String feedStateName(int state) {
        switch (state) {
            case Feed.STATE_SUBSCRIBED:
                return "subscribed";
            case Feed.STATE_NOT_SUBSCRIBED:
                return "not_subscribed";
            case Feed.STATE_ARCHIVED:
                return "archived";
            default:
                return String.valueOf(state);
        }
    }

    private int parsePlayedState(@Nullable Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value) ? FeedItem.PLAYED : FeedItem.UNPLAYED;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            String s = ((String) value).trim().toLowerCase(Locale.ROOT);
            switch (s) {
                case "true":
                case "played":
                    return FeedItem.PLAYED;
                case "false":
                case "unplayed":
                    return FeedItem.UNPLAYED;
                case "new":
                    return FeedItem.NEW;
                default:
                    throw new IllegalArgumentException("Invalid played state: " + value);
            }
        }
        throw new IllegalArgumentException("Invalid played state: " + value);
    }

    @Nullable
    private Long getOptionalLong(Bundle args, String key) {
        if (!args.containsKey(key)) {
            return null;
        }
        Object value = args.get(key);
        if (value instanceof Long) {
            return (Long) value;
        }
        if (value instanceof Integer) {
            return ((Integer) value).longValue();
        }
        if (value instanceof String) {
            return Long.parseLong(((String) value).trim());
        }
        throw new IllegalArgumentException("Invalid long for " + key + ": " + value);
    }

    private int getOptionalInt(Bundle args, String key, int defaultValue) {
        if (!args.containsKey(key)) {
            return defaultValue;
        }
        Object value = args.get(key);
        if (value instanceof Integer) {
            return (Integer) value;
        }
        if (value instanceof Long) {
            return ((Long) value).intValue();
        }
        if (value instanceof String) {
            return Integer.parseInt(((String) value).trim());
        }
        throw new IllegalArgumentException("Invalid int for " + key + ": " + value);
    }

    private boolean getOptionalBoolean(Bundle args, String key, boolean defaultValue) {
        if (!args.containsKey(key)) {
            return defaultValue;
        }
        Object value = args.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return Boolean.parseBoolean(((String) value).trim());
        }
        throw new IllegalArgumentException("Invalid boolean for " + key + ": " + value);
    }

    private Bundle ok(JSONObject json) {
        Bundle b = new Bundle();
        b.putBoolean("ok", true);
        b.putString("json", json.toString());
        return b;
    }

    private Bundle ok(JSONArray json) {
        Bundle b = new Bundle();
        b.putBoolean("ok", true);
        b.putString("json", json.toString());
        return b;
    }

    private Bundle error(String message) {
        Bundle b = new Bundle();
        b.putBoolean("ok", false);
        b.putString("error", message);
        return b;
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                        @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        return null;
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection,
                      @Nullable String[] selectionArgs) {
        return 0;
    }
}
