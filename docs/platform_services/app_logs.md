# App logs and usage

What an app prints and logs is kept in one table, `APP_LOGS`, in the audit logs database. Every server writes to that table, so an app that runs on five pods has one log. The app's Logs tab and the `GetAppLogs` reactor read it.

## What is kept

A line is kept when it was logged while a pixel ran for an app. [AppLogContext](../../src/prerna/logging/AppLogContext.java) marks the thread with the app when a pixel starts, and the mark goes along to pixel jobs and to the user's Python process.

| Source | What it is | Kept from |
| --- | --- | --- |
| `PYTHON` | What the app's Python prints | INFO |
| `JAVA` | What the Java classes in the packages of the app's reactors log | INFO |
| `PIXEL` | A `LogMessage` pixel | INFO |
| `PLATFORM` | What SEMOSS or a library logs while the app runs, such as a failed pixel. Its warnings are left out, since some repeat on every query | ERROR |

Each row has the time in UTC, the level, the server that logged it (`POD`), and the request, insight and user it was logged for. Secrets are masked before a row is stored, and an error of the platform is stored without the pixel that failed. A message longer than 2,000 characters and a stack trace go to `DETAILS`.

## How a line gets there

[AppLogsAppender](../../src/prerna/logging/AppLogsAppender.java) queues each line in memory and writes it in the background within about a second, so logging never waits for the database. If the database is away, lines wait in the queue and are written later. A stopping server writes what is still queued for up to 30 seconds, so give a pod a `terminationGracePeriodSeconds` of at least 60. A server that is killed loses the lines it had not written yet, which is normally the last second.

An app can store 6,000 lines a minute on each server. One line then says that the rest of that minute is not kept.

## How much it adds

What an app itself logs is stored once, in `APP_LOGS`, and no longer in `SERVER_LOGS`. Only errors of the platform during an app's run are in both, so the app's owner and the server's operator each see them. The new volume is mostly what Python prints, which was not stored before.

## Many users

`APP_LOGS_STORE` says where lines are kept ([AppLogStore](../../src/prerna/engine/logging/AppLogStore.java)). Both choices write and read through the same code, so who may read a line does not change.

| Store | In the database | In the cluster's log system |
| --- | --- | --- |
| `DATABASE`, for a small install | Every line | Nothing extra |
| `LOG_SYSTEM`, for many users | Warnings and errors | Every line, printed as one line of JSON with `"log":"APP_LOGS"` for the collector to pick up |

A row takes about 650 bytes with its indexes. With 20 runs a day for each user and 20 lines a run:

| Users | Lines a day | Every line, 14 days | At the busiest |
| --- | --- | --- | --- |
| 5,000 | 2 million | 18 GB | about 350 lines a second |
| 50,000 | 20 million | 180 GB | about 3,500 lines a second |

The busiest time assumes an 8 hour day and a peak five times its average. With `LOG_SYSTEM`, the Logs tab shows warnings and errors, and says that the INFO lines are in the log system. A store that reads them back from one log system can be added beside the two.

## Who can read it

An app's owners read every line. Its editors read the lines of their own requests. Nobody else reads any, since a line can hold what another person typed.

## Usage

Each server counts the calls to each app in memory: how many, how many failed and how long they took ([AppUsage](../../src/prerna/logging/AppUsage.java)). Once a minute, and when it stops, it writes one row for each app that was called to `APP_METRICS` and starts again at zero ([AppUsageAppender](../../src/prerna/logging/AppUsageAppender.java)). `GetAppUsage` adds up the rows of every server.

- **Calls:** a pixel sent to an app. What the app itself runs within the call is part of it and is not counted again.
- **Times:** counted in ranges, such as calls that took up to 300 ms. Ranges of five servers add up to the right answer, and averages or percentiles of five servers do not.
- **People:** one row for each person, app and day in `APP_USERS`. A person can be on two servers, so people are counted by login and never added up.

A server writes no row for an app that nobody called. After two days, the rows of an hour are added up to one row for each app, without the server, so the table stays small.

A server that is killed loses the counts since the last full minute. CPU and memory are the pod's and not an app's, since one pod and one Python process run many apps. Read them in the cluster's own monitoring.

## Settings

| Setting | What it does | When not set |
| --- | --- | --- |
| `APP_LOGS_ENABLED` | Keeps the lines of apps. Needs `AUDIT_LOGS_DATABASE_ENABLED` | off |
| `APP_LOGS_LEVEL` | The lowest level kept: `INFO`, `WARN` or `ERROR` | `INFO` |
| `APP_LOGS_STORE` | `DATABASE` or `LOG_SYSTEM` | `DATABASE` |
| `APP_LOGS_RETENTION_DAYS` | How many days a line is kept | 14 |
| `APP_USAGE_ENABLED` | Counts the calls to apps. Needs `AUDIT_LOGS_DATABASE_ENABLED` | off |
| `APP_USAGE_RETENTION_DAYS` | How many days usage is kept | 30 |
| `SERVER_LOGS_RETENTION_DAYS` | How many days the server's own log lines are kept | all are kept |
| `AUDIT_LOGS_RETENTION_DAYS` | How many days audit records are kept | all are kept |

The queue and the limit per app are attributes of `AppLogsAppender` in `log4j2.xml`. A server whose SEMOSS home has its own `log4j2.xml` needs the new appenders and the `py.native` logger added there.

`POD` is the `POD_NAME` environment variable, or else `HOSTNAME`, which Kubernetes sets to the pod's name.

## Limits

- Python sends each value of `print("a", b)` as a line of its own. Print one string, such as `print(f"a {b}")`, to keep them together.
- What a background thread prints after its pixel has ended belongs to no request, so it is not kept.
