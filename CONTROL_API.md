# ADB Control API

`ControlContentProvider` exposes a synchronous, `adb`-only control interface over Android `ContentProvider.call()`.

## Authority

| Build type | URI |
| --- | --- |
| Release | `content://computer.brett.pod.control` |
| Debug | `content://computer.brett.pod.debug.control` |

## Security

* The provider requires `android.permission.DUMP` (granted to `adb shell`, denied to regular apps).
* `call()` additionally rejects any caller whose UID is not `Process.SHELL_UID` or `Process.ROOT_UID`.

## Invocation format

```bash
adb shell content call --uri content://computer.brett.pod.control --method <method> [--extra <name>:<type>:<value> ...]
```

Common `adb shell content` extra types:

* `s` — string (`--extra url:s:https://example.com/feed.xml`)
* `l` — long (`--extra id:l:42`)
* `i` — int (`--extra limit:i:20`)
* `b` — boolean (`--extra downloaded:b:true`)

## Response format

Every call returns a `Bundle`:

* Success: `ok=true`, `json=<JSON string>`
* Failure: `ok=false`, `error=<message>`

---

## Methods

### Read / Query

#### `list_feeds`

List feeds in the database.

| Extra | Type | Required | Default | Notes |
| --- | --- | --- | --- | --- |
| `state` | string | no | `all` | `all`, `subscribed`, `not_subscribed`, or `archived` |

Returns a JSON array of feed objects (`id`, `title`, `url`, `state`, `last_refresh_attempt`, `auto_download` as `"enabled"`/`"disabled"`/`"global"`, `keep_updated`, `episode_count`).

```bash
adb shell content call --uri content://computer.brett.pod.control --method list_feeds
adb shell content call --uri content://computer.brett.pod.control --method list_feeds --extra state:s:subscribed
```

#### `list_episodes`

List episodes with optional filters.

| Extra | Type | Required | Default | Notes |
| --- | --- | --- | --- | --- |
| `feed_id` | long | no | all feeds | Restrict to one feed |
| `downloaded` | boolean | no | `false` | Only downloaded episodes |
| `unplayed` | boolean | no | `false` | Only unplayed episodes |
| `search` | string | no | `""` | Case-insensitive substring match on episode or feed title |
| `offset` | int | no | `0` | Pagination offset |
| `limit` | int | no | `50` | Maximum items to return |

Returns a JSON array of episode objects (`id`, `feed_id`, `feed_title`, `title`, `pub_date`, `played_state`, `downloaded`, `duration_ms`, `position_ms`, `size_bytes`, `download_url`, `local_file_url`, and when downloaded with a local path: `file_exists`, `file_size_bytes`).

```bash
adb shell content call --uri content://computer.brett.pod.control --method list_episodes --extra feed_id:l:42 --extra limit:i:20
adb shell content call --uri content://computer.brett.pod.control --method list_episodes --extra unplayed:b:true --extra search:s:lego
```

#### `list_downloads`

List currently downloaded episodes (newest first).

| Extra | Type | Required | Default | Notes |
| --- | --- | --- | --- | --- |
| `feed_id` | long | no | all feeds | Restrict to one feed |
| `offset` | int | no | `0` | Pagination offset |
| `limit` | int | no | `200` | Maximum items to return |

```bash
adb shell content call --uri content://computer.brett.pod.control --method list_downloads
```

#### `list_queue`

List episodes currently in the queue in playback order. Each object includes `queue_position`.

```bash
adb shell content call --uri content://computer.brett.pod.control --method list_queue
```

---

### Subscriptions

#### `subscribe`

Download, parse, and subscribe to an RSS/Atom feed URL (with `keep_updated=true`).

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `url` | string | yes | Feed URL |

Returns the saved feed object.

```bash
adb shell content call --uri content://computer.brett.pod.control --method subscribe --extra url:s:https://example.com/feed.xml
```

#### `unsubscribe`

Delete a feed and its episodes/media from the database.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | one of `id` or `url` | Feed ID |
| `url` | string | one of `id` or `url` | Exact feed download URL |

Returns the feed object that was deleted.

```bash
adb shell content call --uri content://computer.brett.pod.control --method unsubscribe --extra id:l:42
adb shell content call --uri content://computer.brett.pod.control --method unsubscribe --extra url:s:https://example.com/feed.xml
```

#### `set_feed_state`

Change a feed's state without deleting it.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | one of `id` or `url` | Feed ID |
| `url` | string | one of `id` or `url` | Exact feed download URL |
| `state` | string | yes | `subscribed`, `not_subscribed`, or `archived` |

Returns the updated feed object.

```bash
adb shell content call --uri content://computer.brett.pod.control --method set_feed_state --extra id:l:42 --extra state:s:archived
```

#### `refresh`

Trigger an immediate feed refresh via `FeedUpdateManager`.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | no | Feed ID; omit to refresh all feeds |

```bash
adb shell content call --uri content://computer.brett.pod.control --method refresh
adb shell content call --uri content://computer.brett.pod.control --method refresh --extra id:l:42
```

---

### Episodes, Queue & Downloads

#### `download_episode`

Start downloading an episode's media immediately.

| Extra | Type | Required | Default | Notes |
| --- | --- | --- | --- | --- |
| `id` | long | yes | — | Episode ID |
| `ignore_constraints` | boolean | no | `true` | Bypass Wi-Fi/charging constraints |

```bash
adb shell content call --uri content://computer.brett.pod.control --method download_episode --extra id:l:12345
```

#### `delete_download`

Delete an episode's downloaded media file while keeping the episode entry.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | yes | Episode ID |

```bash
adb shell content call --uri content://computer.brett.pod.control --method delete_download --extra id:l:12345
```

#### `queue_add`

Add an episode to the queue.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | yes | Episode ID |
| `position` | int | no | 0-based queue index; omit to append |

```bash
adb shell content call --uri content://computer.brett.pod.control --method queue_add --extra id:l:12345
adb shell content call --uri content://computer.brett.pod.control --method queue_add --extra id:l:12345 --extra position:i:0
```

#### `queue_remove`

Remove an episode from the queue.

| Extra | Type | Required | Notes |
| --- | --- | --- | --- |
| `id` | long | yes | Episode ID |

```bash
adb shell content call --uri content://computer.brett.pod.control --method queue_remove --extra id:l:12345
```

#### `set_played`

Set an episode's played state.

| Extra | Type | Required | Default | Notes |
| --- | --- | --- | --- | --- |
| `id` | long | yes | — | Episode ID |
| `played` | boolean or string | yes | — | `true`/`played`, `false`/`unplayed`, or `new` |
| `reset_position` | boolean | no | `false` | Reset playback position when marking |

```bash
adb shell content call --uri content://computer.brett.pod.control --method set_played --extra id:l:12345 --extra played:b:true
adb shell content call --uri content://computer.brett.pod.control --method set_played --extra id:l:12345 --extra played:s:new
```
