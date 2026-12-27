# ADR 0001: Who may run what at the same time

- Status: accepted
- Date: 2026-12-12
- Context: an architecture review found several separate thread models

## Context

boat runs several kinds of work at the same time: scheduled jobs (syncing with the hosters, uploading to the drive,
working through the queue, refreshing the library index, the cleanup), web requests that start some of the same work,
and parallel lookups inside a single request or job (searches, TMDB/TVDB, rclone listings, video probes).

Before this decision each of these had its own thread model (the class names are those of then):

| Where | How |
|---|---|
| `@Scheduled` jobs | the Spring scheduler; the job methods are `@Async` and run on `AppConfiguration.taskExecutor` (one virtual thread each) |
| a job running twice | `DownloadMonitor.runExclusively(name)`, a set of the names of the running jobs; a job that is still running skips the next call |
| uploads | `AtomicBoolean isDownloadInProgress` in `MultifileHosterService`; `onTransferReady` starts the upload job from the status sync through `Parallel.async` |
| web requests | Tomcat threads; `/boat/download` calls `addTransfersToDownloadQueue()` itself, the info page runs four `Parallel.async` calls |
| fan-out inside a step | `Parallel` (virtual threads), `ForkJoinPool(SEARCH_PARALLELISM)` in the search, `newFixedThreadPool` in `BoatController`, `LibraryIndex`, `MediaProxyService`, `DuplicateCleaner` and `TorrentInfoService`, readers of process output in `RcloneClient`, `VideoProbe` and `CloudFileService` |

Each of these worked. But to tell whether two paths could run at the same time, you had to read all of them. For
example, the `/boat/download` request and the scheduled sync both called `addTransfersToDownloadQueue`.

## Decision

1. **A pipeline step runs only as a job.** The steps are:
   - syncing the transfers with the hosters (add to the hoster, update the status);
   - uploading a ready transfer to the drive;
   - one pass over the queue;
   - refreshing the library index;
   - the cleanup.

   Each step has exactly one entry point, a job of `DownloadMonitor` (later its own job runner). The job runs on its
   own thread from `taskExecutor` and is guarded by `runExclusively`. **At most one run of a job is going at any time.**
   A job that is still running skips the next call. Nobody waits for it. A sync that was *requested* meanwhile isn't
   lost: the running one runs once more afterwards, it may have read the transfers before the new one was saved.
2. **Web requests and events only trigger jobs.** A request does not run a step on its own thread. It changes the data
   (for example, it saves a new transfer or a queue entry), and then asks for the job (`jobs.requestSync()`,
   `jobs.requestUpload()`), which returns at once. `onTransferReady` is such a trigger. The exceptions are reads, such
   as the info page, and single short commands on one transfer, such as delete or restart. These save their change with
   optimistic locking (`Transfer.version`), so a job that runs at the same time sees either the old or the new transfer,
   never a mix of both.
3. **Jobs that may overlap are those that touch different data:**
   - Sync and upload may run at the same time. The upload works only on the transfer it picked (`UPLOADING_TO_DRIVE`),
     and the sync leaves transfers in that status alone.
   - Queue, index refresh and cleanup may run at the same time as the others.
   - A job that changes a transfer saves it with optimistic locking. When the save fails, it reads the transfer again
     or leaves it to the next run. It never overwrites a newer change.
4. **Fan-out inside a step uses bounded executors that are passed in.** Blocking IO (HTTP, rclone, ffprobe) runs on
   virtual threads, limited by a semaphore or a pool size per resource: per search engine, per remote, per hoster.
   CPU-bound work stays on the caller's thread. A service gets its executor in its constructor instead of creating a
   pool of its own. That way tests can run it on the calling thread, and the limits are visible in one place.
5. **No job blocks the shutdown for long.** `ShutdownService` stops new uploads and waits only for the one that is
   running (as today), and since the subtitles are put into the videos for the video being written (`core.ShutdownGuard`).

## Consequences

- Whether two things can run at the same time can be read from the list of jobs and their triggers, instead of from
  every caller.
- `/boat/download` gets a little slower to reach the hoster: the transfer is added by the next run of the sync job,
  which is triggered at once, instead of on the request thread. The page shows the transfer as soon as it is saved.
- `Parallel` stays for fan-out of short reads, but not for starting pipeline steps.
- Rule 4 is in `core.Workers`: it has one executor per resource (library listings, media
  lookups, tracker requests, searches) with its limit, Spring creates it once and passes it to the services. The bounded
  ones (`core.BoundedExecutor`) run each task on a virtual thread, a semaphore limits how many run at a time. The
  duplicate cleanup and the re-encode analysis keep a pool per run: its size is a setting (`DUPLICATE_PROBE_THREADS`).

## How it is applied

- `DownloadMonitor` is the job runner, one function per job. The steps are in `TransferSync`, `DriveUploader`,
  `QueueProcessor`, `SubscriptionProcessor`, `LibraryIndex` and `TransferCleanup`.
- `/boat/download` and a restart save the transfer and call `DownloadMonitor.requestSync()`, the queue does so through
  `onTransferAdded`.
- `followTransfers` (every 5 s) runs the status part of the sync under the same guard as the sync, while a hoster works on
  a transfer, and triggers the upload of a ready transfer (e.g. made ready by another instance).
- The upload is guarded in `DriveUploader` itself (`isDownloadInProgress`) instead of by `runExclusively`, and
  `onTransferReady` starts it through `Parallel.async`. The cleanup runs on the scheduler thread, it isn't `@Async`.
- The subtitle downloads, the subtitle fit checks and the transcription came later and have schedules of their own in
  `boat.subtitles`.
