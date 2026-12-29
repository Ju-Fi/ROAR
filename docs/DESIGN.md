# ROAR: design

An RSS reader built from [Why people don't use RSS readers](https://dynomight.net/feed-readers/).
A single-user, local web app: Clojure + SQLite, server-rendered HTML, a little vanilla JS.
No accounts, and no build step except an optional standalone jar (`clojure -T:build uber`). Multi-device sync is deliberately left out (the article: "Worry about it later").

## The six laws, and what each one means here

1. **No unread counts.** No count, badge or "N new" anywhere, including the page title. Show "last published" ages.
2. **No flat list of all recent posts.** Every list is grouped by blog or strictly limited (Picks).
3. **No difficult/annoying choices.** Zero curation still works. Defaults are sane, everything can be undone.
4. **As engaging as the user wants.** One slider: "what I say I like" ↔ "what I actually read".
5. **Good tradeoffs.**
6. **Different sets of tradeoffs.** Three top-level views: Menu, Shelves, Picks.

## Views

|Path       |Name         |What it does                                                                                                                                                                                                                                                                                                                                                                                                            |
|-----------|-------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
|`/`        |Menu         |The article's "third way". Blogs sorted by newest *visible* post, each with its last N visible posts (N from settings, default 3) as `· Title [3h]`. Opened posts are greyed and never disappear. Filtered posts neither show nor move the blog up. Blogs with no visible posts are absent.                                                                                                                             |
|`/shelves` |Shelves      |Coloured initial tiles, alphabetical within four buckets by how much the user really reads: *special friends*, *occasional reads*, *deep cuts*, *fond memories*. Buckets change slowly. A corner mark: green = published in the last 7 days; orange = has a recent unopened post we think you'd like (orange wins). Clicking a tile opens an instant inline panel of its recent posts (already in the page, no request).|
|`/picks`   |Chef's choice|At most 5 unopened posts, at most one per blog, from the last 30 days, best predicted score first. Says plainly that it isn't comprehensive.                                                                                                                                                                                                                                                                            |
|`/levels`  |Levels       |One screen, every subscription, four levels. Drag tiles between them; each tile also has a keyboard-accessible select.                                                                                                                                                                                                                                                                                                  |
|`/feed/:id`|Blog         |**All** posts, then a FILTERED section showing each hidden post with the reason in blue. Clicking a rule reason edits or deletes that rule. The filter builder is here, and changes show at once.                                                                                                                                                                                                                       |
|`/post/:id`|Reader       |The post. Resumes where you stopped; footnote popovers; tables, maths etc. work; ☺ / ☹.                                                                                                                                                                                                                                                                                                                                 |
|`/add`     |Add          |Leads with the easy way (share / bookmarklet), then search-or-paste, then OPML.                                                                                                                                                                                                                                                                                                                                         |
|`/settings`|Settings     |Slider, N posts per blog, banger threshold, OPML export.                                                                                                                                                                                                                                                                                                                                                                |
|search box |everywhere   |Instant: blogs by prefix first, then posts.                                                                                                                                                                                                                                                                                                                                                                             |

## Subscription levels

| key | label | effect on Menu and Picks |
|---|---|---|
| `always` | always show immediately 🥇 | every post not hidden by a rule |
| `batch` | batch 'em up 🥈 | posts appear together, once a week: visible once published before the latest Sunday 00:00 local time |
| `bangers` | bangers only 🥉 | only posts with predicted score ≥ threshold (default 3.5) |
| `sometimes` | sometimes foods | never; reach them from Shelves, search or the blog page |

New feeds start at `always` with `level-source "auto"`. While "auto", the algorithm may move a feed **one step** at a time, at most once every 14 days, never before the feed is 14 days old, and never to `sometimes`. When the user sets a level it becomes `"user"` and the algorithm leaves it alone until they choose "let ROAR decide". Shelves are always algorithmic: at most one bucket step every 14 days.

## Rules

A rule belongs to one feed (`feed-id`) or, when `feed-id` is nil, to all feeds.

| field | op | value | hides a post when | reason text |
|---|---|---|---|---|
| `title` | `contains` | text | title contains it (case-insensitive, whole-word boundaries) | `“Open Thread” ∈ title` |
| `tags` | `contains` | text | a tag equals it (case-insensitive) | `economics ∈ tags` |
| `author` | `contains` | text | author contains it (case-insensitive) | `“Bob” ∈ author` |
| `words` | `at-least` | N | word count < N | `number of words = 312 < 1000` |
| `words` | `at-most` | N | word count > N | `number of words = 4927 > 3000` |

Other reasons: `predicted score = 2.71 < 3.5` (bangers), `waiting for Sunday's batch` (batch), `sometimes foods` (level).

**Suggested rules.** When the user ☹s a post, look at the feed's ☹ posts. If at least 3 (including this one) share a title phrase of 1–3 words (longest phrase wins; a single word must not be a stopword; phrases must not start or end with a stopword), a tag, or an author, and no ☺ post in that feed matches, offer: `You've ☹-ed 7 posts from alice's blog with “Open Thread” in the title. Filter those?` Order of preference: title, tag, then length (every ☹ post longer than every ☺ post and than 1000 words, with ≥2 ☺ posts; value rounded down to 100s), then author. An author who wrote all of the feed's posts is never suggested, nor is a tag or phrase on more than 60% of its posts. Dismissed suggestions never return, and an existing rule is never re-suggested.

## Predicted score

Small on purpose. Logistic regression in plain Clojure, retrained lazily after new signals.

- Features (binary): the feed; each title word and bigram, both global and crossed with the feed; tags, both ways; author; length bucket (<300, <1000, <3000, ≥3000) crossed with feed.
- Explicit examples: ☺ → 1, ☹ → 0, weight `2·(1-s)`.
- Implicit examples, weight `s`: opened and read ≥ 50% → 1; opened, < 15% read, and ≥ 1 day ago → 0 at half weight; never opened, 14–90 days old, and arrived after subscribing → 0 at a fifth weight. A post with a rating still gives its implicit example.
- `s` is the slider, 0..1, default 0.6.
- The score is `1 + 4·p`. The bias is fixed at logit(0.625), so with no evidence p = 0.625 and the score is exactly 3.5, which counts as visible. L2 regularisation pulls toward that.
- The ordering is only ever used in Picks and Shelves marks; Menu order is never algorithmic, so it stays predictable.

## Architecture and contracts

Time is epoch **milliseconds** (long) everywhere; anything time-dependent takes `now` explicitly. DB rows come back as maps with unqualified kebab-case keyword keys. `db` is always a next.jdbc datasource.

```
roar.time     (ago now ms) => "now" "5m" "3h" "4d" "3w" "7mo" "2y"; (parse-date s) => ms or nil (RFC-822 incl. odd zones, ISO-8601, date only)
roar.html     (sanitize html base-url) => safe HTML string
              (render html post-url) => reader HTML: footnotes annotated, tables wrapped
              (text html) => plain text   (word-count html) => long
roar.feed     (parse body-string base-url) => {:title :site-url :description :posts [{:guid :url :title :author :published-at :content-html :tags [str]}]} or nil if not a feed
              (discover html base-url) => [feed-url ...] from <link rel=alternate>
roar.fetch    (fetch-url url {:etag :last-modified}) => {:status :body :url(final) :etag :last-modified} ; throws ex-info with a human message
              (find-feed input) => {:url feed-url :parsed parsed :etag :last-modified} ; accepts any page URL or bare domain; tries discovery, then /feed /rss /atom.xml /feed.xml /rss.xml /index.xml; throws ex-info with a human message
roar.db       (open path) => datasource, schema up to date ; ":memory:" is not supported, tests use temp files
roar.migrations (migrate! db) runs the schema steps a database has not had yet
roar.model    (train examples) => model ; (score model post feed) => double 1..5
roar.curate   pure functions: rule-reason, hidden-reason, reading-bucket, auto-level, suggest-rule, batch-boundary
roar.app      the facade below; the only namespace the web layer calls
roar.refresh  (start! db) => 0-arg stop fn. Every 30 min, conditional GET, ≤6 at once, isolated failures
roar.opml     (parse s) => [{:url :title}] ; (emit feeds) => string
roar.demo     (seed! db now) => realistic offline demo data, covering every feature
roar.main     CLI: --port 7777 --host 127.0.0.1 --db data/roar.db --allow-host NAME (repeatable) --demo
roar.web      (handler db opts) => ring-style handler fn; opts {:allowed-hosts #{...}}
roar.web.*    views/pages
```

### Database

The schema is the list of steps in `roar.migrations`; `PRAGMA user_version` holds how many a database has had. Opening one runs the missing steps in a single transaction, so an upgrade happens entirely or not at all, and a database from a newer ROAR is refused. **To change the schema, append a step; never edit a released one.**

The database is the last word on what may be stored; the app validates first only to give a better message.

- Tables use foreign keys that cascade, and `CHECK`s for levels, buckets, ratings, fractions, rule shapes and setting ranges. "Automatic never means sometimes foods" and "nothing is read without being opened" are `CHECK`s too. Adding a level, bucket or rule field therefore needs a step.
- `rules_are_distinct` makes repeated rules impossible, counting "all feeds" as a feed.
- A blog's last published date is not stored: the `feed_details` view reads it from the posts index.
- Deleting a post removes it from the search index by trigger.
- Write `ON CONFLICT DO NOTHING`, not `INSERT OR IGNORE`, which also silently drops rows that fail a `CHECK`.
- `posts.tags` is a newline-separated list, short of first normal form on purpose: tags are only ever read and written with their post.

### `roar.app`

A **feed** map: `:id :url :site-url :title (custom title if set) :description :level :level-source :bucket :added-at :last-published-at :last-error`.
A **post** map: `:id :feed-id :feed-title :url :title :author :published-at :tags [str] :word-count :opened-at :read-fraction :position :rating(-1/0/1) :score :hidden-reason`, where `:hidden-reason` is nil or `{:kind :rule|:score|:batch|:level :text str :rule-id id-or-nil}`. `:content-html` is only on `post`.

```
(menu db now)                 => [{:feed feed :posts [post]}]           ; per Views
(shelves db now)              => [{:bucket "special friends" :feeds [feed + :mark nil|:new|:pick, :posts [last 5 posts, hidden included]]}]  ; always all four, in order
(picks db now)                => [post]
(levels db)                   => [{:level "always" :label str :feeds [feed]}]  ; always all four, in order
(feed-page db now feed-id)    => {:feed feed :visible [post] :filtered [post] :rules [rule] :tags [str by frequency]} or nil
(post db now post-id)         => post with :content-html, or nil
(open-post! db now post-id)
(progress! db now post-id {:fraction 0..1 :position str})               ; keeps max fraction, latest position
(rate! db now post-id rating) => suggestion or nil                      ; {:feed-id :field :op :value :text}
(dismiss-suggestion! db suggestion)
(add-rule! db {:feed-id :field :op :value}) => rule                     ; validates, throws ex-info {:type :invalid}
(update-rule! db id {:op :value})    ; :invalid if it would repeat another rule
(delete-rule! db id)
(set-level! db now feed-id level)                                       ; level "auto" hands control back
(rename-feed! db feed-id title)
(subscribe! db now input)     => {:feed feed :new? bool}                ; network; throws ex-info with human message
(unsubscribe! db feed-id)     => soft delete   (resubscribe! db feed-id) => undo
(store-feed! db now feed-url parsed caching) => feed                    ; no network; used by subscribe!, refresh, demo and tests
(search db now q)             => {:feeds [feed] :posts [post] :directory [{:title :url :site-url}]}
(settings db)                 => {:slider 0.6 :posts-per-feed 3 :threshold 3.5}
(set-setting! db k v)         ; validates and clamps
(share-token db)              => random token, created once
(import-opml! db now s)       => {:added n :failed n}                   ; adds feeds without fetching; refresh fills them in
(export-opml db)              => string
(tidy! db now)                ; moves buckets and auto levels; run by refresh and at startup
```

Search: blogs whose title (or any title word, or domain) starts with q, title-prefix matches first, then blogs containing q; posts via FTS5 with prefix matching; any user input is safe (quotes, `*`, `-`, empty). `:directory` is not-yet-subscribed blogs from `resources/directory.edn` (`[{:title :url :site-url}]`, may be missing) by the same match.

### Web contract

- Pages are server-rendered with hiccup 2 (`hiccup2.core/html`, which escapes strings). Static files are under `resources/public`, served at `/static/*`.
- JSON endpoints for JS, all `POST` with JSON bodies: `/api/post/:id/progress`, `/api/post/:id/rate`, `/api/rules`, `/api/rules/:id`, `/api/rules/:id/delete`, `/api/suggestions/dismiss`, `/api/feed/:id/level|rename|unsubscribe|resubscribe`, `/api/subscribe`, `/api/settings`; `POST /api/import` takes raw OPML text. `GET /api/search?q=`. `GET /export.opml`. `GET /manifest.webmanifest`.
- `GET /share/:token?url=&text=&title=` subscribes at once and shows the feed with an Undo; it is the PWA share target and the bookmarklet's target. The URL may arrive in `text`. A wrong token gets a confirm page, never a subscription.
- Safety: every POST needs a same-origin `Origin` (or `Sec-Fetch-Site: same-origin`); the `Host` header must be localhost, 127.0.0.1, [::1] or an allowed host (stops DNS rebinding); feed HTML is sanitised when stored and the CSP allows scripts only from 'self', so there are **no inline scripts or handlers**. Style attributes are allowed because KaTeX needs them.

### Reader details

- **Position** is `"blockIndex:offsetWithinBlock"` over the top-level blocks of the article, so it survives resizing. Saved while scrolling (debounced) and with `sendBeacon` on pagehide. Reopening resumes quietly, with a small "start from the top" link.
- **Footnotes must always work.** The server annotates references (`data-fn="target id"`) for: any in-page `#` link (also when written as the full post URL + hash) whose target exists and which looks like a reference (inside `<sup>`, or text like `1`, `[1]`, `*`, `†`, or a footnote-ish class/rel/id); and plain-text `[1]` markers, when a later block starts with `[1]` or `1.` under a Notes/Footnotes heading. Backlinks (`↩`) are stripped from the popover. Hover or click shows the popover; Esc or clicking away closes it; keyboard focus works.
- Tables scroll sideways inside a wrapper. `<details>`, MathML, `<picture>`, nested blockquotes and lists survive sanitising. LaTeX in `$$…$$`, `\(…\)`, `\[…\]` is rendered with vendored KaTeX. Iframes become plain links to the embed. Images are lazy with `referrerpolicy=no-referrer`; relative URLs are made absolute.

### Look

Calm, typographic, plenty of whitespace. One column (~42rem). System serif for reading, system sans for the interface; light and dark via `prefers-color-scheme`. Menu looks like the article's mock: blog name, then `· title [age]`. Tiles are rounded squares in red/blue/green/yellow with a white initial and the blog name beneath. Copy is plain: say what is true or what a control does, with real numbers where there are some, and let the article's own phrases ("bangers only", "sometimes foods", "Chef's choice") be the only whimsy. No "we" or "I": the app is a program on the user's computer. Hovering an age shows the full date, and hovering "min read" the word count. Empty states say what to do next. Keyboard: `/` search, `g m` `g s` `g p` views, `j`/`k` move through links.
