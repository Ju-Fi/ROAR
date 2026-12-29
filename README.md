# ROAR

An RSS reader without unread counts, built from
[Why people don't use RSS readers](https://dynomight.net/feed-readers/).
It is a small web app for one person that runs on your own computer: Clojure,
SQLite, server-rendered pages and a little JavaScript. There is no account and
no build step, though you can build a standalone jar. The full specification is in [docs/DESIGN.md](docs/DESIGN.md).

## The article's ideas, and where they are

| Idea | In ROAR |
|---|---|
| No unread counts | No count or badge anywhere. Blogs show how long ago they last published. |
| No flat list of all recent posts | Lists are grouped by blog, or strictly limited. |
| No annoying choices | Everything works with no setup. Defaults are sensible and choices can be undone. |
| As engaging as you want | One slider in Settings, from "what I say I like" to "what I actually read". |
| Different tradeoffs for different moods | **Menu**: blogs by newest post, a few titles each. **Shelves**: blogs grouped by how much you really read them. **Picks**: at most five suggestions. |
| Some blogs matter more, or post too much | **Levels**: show immediately, weekly batch, bangers only, or sometimes foods. ROAR adjusts a blog gently until you choose its level. |
| Filtering you can see | Filter by title, tag, author or length. Each blog's page lists what was hidden and why. After a few ☹ it may suggest a filter. |
| Adding a blog is easy | Share a page to ROAR, use the bookmarklet, paste any address, search, or import OPML. |
| Reading is pleasant | Resumes where you stopped, footnotes open in place, tables and maths work. |

Predicted scores come from a small model trained on your own ratings and
reading. Nothing about your reading leaves your computer. Fetching feeds, and
loading the images in posts, does contact the sites concerned.

## Requirements

- JDK 17 or newer
- The [Clojure CLI](https://clojure.org/guides/install_clojure), unless you run
  the [standalone jar](#as-a-single-jar)

The first run downloads the dependencies.

## Running it

```sh
bin/roar          # then open http://127.0.0.1:7777/
bin/roar --demo   # invented blogs in a throwaway database
```

Feeds are refreshed at startup and every 30 minutes, and imported ones right
away. Demo mode does no scheduled refreshing.

| Option | Meaning |
|---|---|
| `--port N` | Port to listen on (default 7777) |
| `--host HOST` | Address to listen on (default 127.0.0.1) |
| `--db PATH` | Database file (default `data/roar.db`, relative to this folder, or for the jar to the folder you start it in) |
| `--allow-host NAME` | Also accept requests addressed to `NAME` (repeatable) |
| `--demo` | Try it with invented blogs |
| `--help` | Show the options |

Your subscriptions and history are in the database file. Settings can export
the subscriptions as OPML. ROAR used to be called op-reader, and still opens
`data/op-reader.db` if there is no `data/roar.db`.

A new version upgrades the database when it first opens it. Older versions
cannot use it after that, so copy the file first, with ROAR stopped, if you
might want to go back.

## As a single jar

```sh
clojure -T:build uber    # writes target/roar.jar
```

The jar contains everything, so the machine it runs on needs only Java 17 or
newer. Copy it over and give the database a fixed place:

```sh
java -jar roar.jar --db /var/lib/roar/roar.db
```

It takes the same options as `bin/roar`. To update, replace the jar and
restart; the database is kept, and upgraded if need be. On a server, read the next section first.

## Using it from a phone

**ROAR has no login.** Anyone who can reach it can read and change
everything, so only expose it to a network you trust, never the open internet.

- **With HTTPS (recommended).** Put it behind a private network such as a
  tailnet, or a reverse proxy that does its own authentication. Start it with
  `--allow-host` and the name you use. The proxy should pass the `Host` header
  through.
- **On your home network.** `bin/roar --host 0.0.0.0 --allow-host 192.168.1.20`
  (use your computer's address). Reading works, but phones will not install it
  or offer it in the share sheet without HTTPS.

The **Add** page explains the rest. On Android, install it from the browser and
it appears in the share sheet. On iPhone, make a Shortcut that opens the share
address shown there. That address contains a private key, so keep it to
yourself.

## Tests

```sh
clojure -M:test                        # everything
clojure -M:test roar.html-test    # only the namespaces you name
node --check resources/public/app.js   # optional, needs Node
```

Tests use temporary database files and need no network.

## Deliberately left out

- Syncing between devices, and accounts ("worry about it later", as the article says).
- Unread counts and a list of everything.
- Fetching full articles for feeds that only publish summaries.
- Offline reading.
