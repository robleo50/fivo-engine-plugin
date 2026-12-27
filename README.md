# Fivo engine plugin

An optional plugin for Mirth Connect 4.5.2 and Open Integration Engine (OIE) 4.7.0. It runs
inside the engine and does three things:

- **Guard, watch only.** It checks each saved channel against a few fixed rules and records what
  it finds. It refuses nothing: a save, a deploy and a message always go through.
- **Record.** It keeps a numbered and chained record of channel saves, deploys, sign-ins and a
  few other engine events, whichever program made them.
- **Lineage.** It records which message became which when one channel hands a message to
  another, by number only.

Fivo's gateway reads the plugin over the engine's own API. The plugin opens no connection of its
own, makes no table in the engine's database, and ships no library: it uses the Bouncy Castle,
Jackson and Rhino that both engines carry. Fivo works without the plugin.

This repository is a copy of the plugin's source, published so that the people who run it can read
exactly what runs in their engine.

## Licence

The source is available to read under the [PolyForm Strict License 1.0.0](LICENSE): you may read it
and use it for noncommercial purposes, and you may not change it or distribute it. Customers run
the plugin under their contract with Linkworks Inc, which is what gives them the right to use it in
their business. This is not an open-source licence, and pull requests are not accepted here. The
engines it runs in keep their own licences: see [NOTICE](NOTICE).

## What it never keeps

A record holds numbers, ids, fixed codes and times. No message content, no script text, no
password, no host, no name of a person, a channel or a connector, and no detail of an engine
event (those can hold a mail password or a patient id, so they are never read). An error leaves
the name of its Java class and nothing of its message.

## Build

Needs Docker, bash, curl, Node (for the test signatures) and a scratch folder outside the repo.
Nothing is written into the repo and no engine file is committed.

```bash
export FIVO_PLUGIN_WORK=/path/to/scratch
./build.sh mirth      # Mirth Connect 4.5.2, Java 8 class files
./build.sh oie        # OIE 4.7.0
```

Each build takes the engine's own libraries from the official release (checked by the image
digest for Mirth and by the SHA-256 of the release file for OIE), compiles in a JDK container,
runs the unit tests (JUnit, checked by its SHA-256) and writes
`$FIVO_PLUGIN_WORK/dist/<family>/fivo-<family>-<engine version>-<plugin version>.zip`. The Mirth
build stops if its class files are not Java 8 (it reads the version from a class file).

## Install

1. In the engine's Administrator, Extensions, install the zip for that engine family (or
   `POST /api/extensions/_install`).
2. Put Fivo's public key in the file `appdata/fivo/fivo-public-key.txt` of the engine's folder
   (see below).
3. Restart the engine. An installation needs a restart; so does a removal.

After the start, `GET /api/extensions/fivo/status` answers, and the engine log has two lines of
the plugin: that it started, and what `guard` and `lineage` are.

## The public key file

Rules arrive as a set signed by Fivo. The plugin checks the signature with one public key, read
from `extensions/fivo/fivo-public-key.txt` or, if that is not there,
`appdata/fivo/fivo-public-key.txt`. The second place survives a new installation of the plugin.
The file holds Fivo's Ed25519 command signing public key: the 32 raw bytes as base64url on one
line (the form the gateway pins), or a PEM public key. It is not a secret.

Without the file the plugin accepts no rule set and answers `no_key`. Without a rule set it still
records saves, with no rule hit: it cannot know what is inside the network or approved.

## The switch file

`appdata/fivo.properties` in the engine's folder, read once a second. No file means on.

| Key                    | Meaning                                                                    |
| ---------------------- | -------------------------------------------------------------------------- |
| `enabled=false`        | The plugin does nothing; `status` says `off`. The change leaves a record.  |
| `queue.capacity=<n>`   | Places in each bounded queue, read at engine start (default 10000)         |
| `record.keep_days=<n>` | Days of record kept, read at engine start (default 30)                     |
| `record.cap_mb=<n>`    | Size cap of the record files in MB, read at engine start (default 2048)    |
| `lineage.keep_days`    | Days of lineage kept, read at engine start (default 30)                    |
| `lineage.cap_mb=<n>`   | Size cap of the lineage files in MB, read at engine start (default 2048)   |
| `test.fault.<hook>`    | Test only: the plugin's own work in that hook fails (`exception`, `error`) |
| `test.record.cap_kb`   | Test only: the record's cap in KB (`test.record.reserve_kb`: its reserve)  |

Only this file turns the plugin off; no API call can.

## Folders it writes

All under `appdata/fivo/` in the engine's folder:

| Path                       | What                                                                                |
| -------------------------- | ----------------------------------------------------------------------------------- |
| `records/YYYY-MM-DD.jsonl` | The record, one file a day (UTC), one line an entry: `<hash> <line>`                |
| `chain.json`               | The chain's id, the last number and hash of the days already pruned, and why        |
| `lineage/YYYY-MM-DD.bin`   | Lineage, one file a day, 64 bytes a handoff                                         |
| `rules.json`               | The last rule set Fivo signed, with its signature; checked again at each start      |
| `counters.json`            | Numbers for a person at the server: handoffs, time spent, losses; written every 5 s |
| `fivo-public-key.txt`      | Put there at installation (see above)                                               |

Record and lineage files are written by their own threads behind bounded queues. A file is forced
to the disk when its oldest entry not yet forced is a second old, at a day change, before a
deletion and when the engine stops: a power cut loses at most the last second. `GET /records` and
`GET /status` force first what is unforced and name only entries that are on the disk, so nothing
Fivo collected can be lost by a power cut; a force that fails is counted (`force_errors` in
`counters.json`), tried again after a second, and its entries are not answered until it worked. A save, a deploy or
a message never waits for the disk: when a queue is full or the disk cannot be written, the entry
is dropped and counted, and the count becomes a `lost` entry of the record as soon as writing
works again. Events have their own places in the record's queue and every other kind has its own,
so a flood of events cannot push a save out.

## The size of the record

An entry is about 170 bytes. A flood is the risk: any signed-in engine user who reads messages in
a loop adds entries, up to about 11 GB a day. So the record files have a cap, `record.cap_mb`,
2 GB by default.

- Over the cap whole days go, the oldest first, as days older than `record.keep_days` do. The last
  number and hash of what went are saved first, so the chain goes on, and a `pruned` entry says
  what went and why (`days` or `cap`).
- Today's file is never deleted. When it alone reaches the cap, `event` entries stop until the
  next day (UTC). They are counted, and the count becomes a `lost` entry.
- Saves, deploys, rule sets, starts, switches and errors are still recorded then, in a reserve of
  64 MB above the cap. When that is full too they are counted as lost as well.
- The day after such a flood, yesterday's file is over the cap by itself and goes with the first
  entry of the new day.

The lineage files have their own cap (`lineage.cap_mb`).

## Engine events it records

The plugin copies the name of an engine event as a fixed code, never an attribute. Both engines
audit the same operations (175 on Mirth 4.5.2, 176 on OIE 4.7.0, read from their servlet
interfaces; 94 of them write an event). Recorded:

| Code                                        | Engine event names                                                                        |
| ------------------------------------------- | ----------------------------------------------------------------------------------------- |
| `login`, `logout`, `logout_inactive`        | Login; Logout; Logged out due to inactivity                                               |
| `message_view`                              | Get message content; Accessed PHI                                                         |
| `attachment_view`, `attachment_export`      | Get attachment; Export Attachment                                                         |
| `message_search`                            | Get messages by page limit; Queried PHI                                                   |
| `message_export`                            | Export message; Export all messages; Successfully exported messages                       |
| `message_remove`                            | Remove message; Remove messages; Remove all messages                                      |
| `message_reprocess`, `message_send`         | Reprocess messages; Process messages                                                      |
| `message_import`                            | Import message; Import messages on the server                                             |
| `settings_change`, `configuration_restore`  | Set server settings; Set server configuration                                             |
| `global_scripts_change`                     | Set global scripts                                                                        |
| `configuration_map_change`                  | Set configuration map                                                                     |
| `user_create`, `user_change`, `user_remove` | Create new user; Update user; Remove user                                                 |
| `user_password_change`                      | Update a user's password                                                                  |
| `extension_install`, `extension_remove`     | Install extension; Uninstall extension                                                    |
| `extension_switch`                          | Enable or disable an extension                                                            |
| `code_template_change`                      | Update code template; Update code template libraries; Update code templates and libraries |
| `code_template_remove`                      | Remove code template                                                                      |
| `channel_remove`, `channel_enable_change`   | Remove channel; Remove channels; Set channel enabled flag                                 |
| `channel_undeploy`                          | Undeploy channels                                                                         |
| `alert_change`                              | Create alert; Update alert; Remove alert; Enable alert; Disable alert                     |
| `events_export`, `events_remove`            | Export all events; Remove all events                                                      |

Audited by the engine and not recorded, with the reason:

| Engine event names                                                                                                                                                                                                                                                                                    | Why not                                                                             |
| ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------- |
| Create channel; Update channel; Deploy channels; Redeploy all channels                                                                                                                                                                                                                                | A save and a deploy have their own entries, with the channel and revision           |
| Get search results count                                                                                                                                                                                                                                                                              | A number, no content                                                                |
| Get channel; Get channels; Get alerts; Get alert info; Get code templates; Get code template library; Get global scripts; Get configuration map; Get server configuration; Get resources; Get libraries; Get encryption settings; Get password requirements; Get status (twice); Get database task(s) | Reads of the configuration, not of a message; many are made by every client all day |
| Start, stop, pause, resume and halt channels; Start and stop connectors; Clear statistics; Clear all statistics; Start pruner; Stop pruner; Run and cancel database task; Set channel initial state                                                                                                   | Controls, no change of a channel's definition and no content                        |
| Update channel groups; Update channel tags; Set channel dependencies; Set channel metadata; Set resources; Reload resource; Update database drivers; Set plugin properties; Send Test Email                                                                                                           | Changes of settings around channels                                                 |
| Check if user is logged in; Check a password against requirements.; Login notification accepted; Set user preference(s)                                                                                                                                                                               | No sign-in, no change of a user's rights                                            |

Not audited by the engine itself, so the plugin cannot see them: "Get attachments by message ID"
(the list of a message's attachments, which can come with their content), "Get DICOM message",
"View Server Log", the global maps and a channel's connection log.

## The rules

| Code                  | Hit when                                                                                                  |
| --------------------- | --------------------------------------------------------------------------------------------------------- |
| `outside_no_tls`      | A connector connects to an address outside the network without encryption, on a channel with patient data |
| `new_outside_address` | A connector connects to an outside address that is not in the rule set's approved list                    |
| `tls_checks_off`      | TLS manager settings are on with the host name check off, or with both revocation checks off              |
| `retention_short`     | The channel prunes its messages, or their content, sooner than the rule set's `min_prune_days`            |
| `broken_route`        | A Channel Writer points at a channel id the engine does not have                                          |
| `address_at_run_time` | An address, port or target channel holds `${...}`: it is made when a message passes (a warning)           |

Fivo sends every rule set with `new_outside_address` set to `off` and an empty `approved` list:
nobody approves an address. The plugin adds a hit only for a rule that is `on`.

"Inside" is this machine and the CIDR blocks and host suffixes of the rule set. A host name is
never looked up. The rules read the channel as the engine stored it.

It judges only an address it can read as a host. A database URL, a script and a folder get no hit.

## The API

Five calls under `/api/extensions/fivo`, behind the engine's sign-in, as every engine call:
`GET /status`, `GET /records`, `POST /rules`, `GET /lineage/next`, `GET /lineage/previous`. Every
answer is JSON sent as `text/plain`; `POST /rules` takes its JSON body as `text/plain` too.

## Removal

Uninstall "Fivo" in the engine's Administrator, Extensions (or `POST /api/extensions/_uninstall`
with the body `fivo`), and restart the engine. The engine then runs as before the installation.
`appdata/fivo/` and `appdata/fivo.properties` stay on the server: they hold the record, and a
person decides whether to keep or delete them.

## Limits

- Watch only. Nothing is refused in this release.
- Whoever controls the engine's server can rewrite entries the gateway has not collected yet, and
  can switch the plugin off; both leave traces the gateway reports (a broken chain, a `switch`
  entry, a plugin that is gone).
- When another plugin holds the channel controller or the engine controller with a higher weight
  (Fivo declares -1000), the plugin steps aside: `status` says `taken`, and saves and deploys, or
  deploys and handoffs, are not seen. Engine events are still recorded.
- A handoff into a channel that splits a batch gives one hop, with the number of the last message
  of the batch.
- A message a script sends on with its own code (an HTTP call, a database write) is not a handoff.
- Code templates and global scripts are not guarded; scripts are not read.
- An engine event carries its channel only in its details, which are never read, so `channel` of
  an `event` entry is always null. Saves and deploys have their own entries with the channel id.
- Lost hops are counted in `status` (`lineage_lost`) since the engine started; the count is not
  kept across a restart.
- A power cut loses the entries and hops of the last second at most, and nothing says so. None of
  those entries was ever given to the gateway.
- A record that reached its cap loses its oldest days, also when Fivo's gateway had not collected
  them yet; the `pruned` entry says which numbers went, not what they said.
- The engine writes no event for the list of a message's attachments, so that read leaves no entry.
- A lineage question reads the kept days from the oldest and gives up after two seconds; the
  answer then says `complete: false`.
- A clone of an engine has the same server id, so a rule set for one fits the other.
