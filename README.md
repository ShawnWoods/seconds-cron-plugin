# Seconds Cron Trigger

Seconds Cron Trigger adds a job trigger that works like the built-in "Build periodically" trigger, with one extra
field at the front: the second of the minute. The built-in trigger cannot schedule more often than once a minute;
this trigger can schedule builds down to one-second intervals while keeping the familiar Jenkins cron syntax for
everything else.

Requires Jenkins 2.528.3 or newer.

## Schedule syntax

Each entry has six fields separated by spaces or tabs:

```
SECOND MINUTE HOUR DOM MONTH DOW
```

| Field  | Meaning          | Allowed values                      |
|--------|------------------|-------------------------------------|
| SECOND | second of minute | 0-59                                |
| MINUTE | minute of hour   | 0-59                                |
| HOUR   | hour of day      | 0-23                                |
| DOM    | day of month     | 1-31                                |
| MONTH  | month            | 1-12                                |
| DOW    | day of week      | 0-7, where 0 and 7 are both Sunday |

The SECOND field accepts the following forms. Several forms can be combined in a comma-separated list, for example
`0,15,30-35`.

| Form         | Meaning                                                        |
|--------------|----------------------------------------------------------------|
| `N`          | second `N`                                                     |
| `N-M`        | every second from `N` to `M`                                   |
| `N-M/S`      | every `S`th second from `N` to `M`                             |
| `*`          | every second                                                   |
| `*/S`        | every `S`th second, starting at 0                              |
| `H`          | one hashed second, stable for the job                          |
| `H/S`        | every `S`th second, starting at a hashed offset below `S`      |
| `H(N-M)`     | one hashed second between `N` and `M`                          |
| `H(N-M)/S`   | every `S`th second from a hashed offset, between `N` and `M`   |

Values must be within 0-59, a range must not run backwards, a step must be positive, and for the `H` forms the step
must not be larger than the range.

The remaining five fields, a leading `TZ=` line, `#` comment lines, blank lines, multi-line specs (one entry per
line, a build starts when any entry matches) and aliases such as `@hourly`, `@daily` or `@midnight` behave exactly as
in the built-in "Build periodically" trigger. See the
[Jenkins cron syntax](https://www.jenkins.io/doc/book/pipeline/syntax/#cron-syntax). Aliases fire at a hashed second.

Not supported: `?`, `L`, `W`, `#` (nth weekday), and month or day names.

## Examples

| Expression            | Meaning                                                       |
|-----------------------|---------------------------------------------------------------|
| `* * * * * *`         | every second                                                  |
| `*/15 * * * * *`      | every 15 seconds                                              |
| `0,30 * 9-17 * * 1-5` | at seconds 0 and 30 of every minute, 09:00-17:59 on weekdays |
| `H * * * * *`         | once a minute, at a second that is stable for the job         |
| `H/10 * * * * *`      | every 10 seconds, starting at a hashed offset                 |
| `45 15 8 * * *`       | every day at 08:15:45                                         |
| `0 0 12 1 * *`        | at 12:00:00 on the first day of every month                   |

A schedule in a specific time zone:

```
TZ=Europe/London
30 0 9 * * 1-5
```

## Usage

### Freestyle and other configurable jobs

In the job configuration, under **Triggers**, select **Build periodically with seconds** and enter the schedule.
The form shows the next two run times, or an error naming the line that could not be parsed.

### Declarative Pipeline

```groovy
pipeline {
    agent any
    triggers {
        secondsCron('*/30 * * * * *')
    }
    stages {
        stage('Build') {
            steps {
                echo 'Building'
            }
        }
    }
}
```

### Scripted Pipeline

```groovy
properties([pipelineTriggers([secondsCron('*/30 * * * * *')])])
```

As with any Pipeline trigger, the schedule takes effect after the Pipeline has run once, so start a new job by hand the
first time. Jenkins then keeps the schedule with the job and not in the workspace, so a Pipeline can wipe its workspace
or check out a fresh copy on every run. A schedule changed in the Jenkinsfile takes effect with the next run.

## Behaviour

- Builds are queued with no quiet period and show "Started by timer", the same cause as the built-in trigger.
- Jenkins does not queue a second identical build while one is already waiting, so a job that runs longer than its
  interval does not pile up a backlog. Pipelines allow concurrent builds by default, so a slow Pipeline starts a new run
  at every fire time while earlier runs are still going; add `disableConcurrentBuilds()` to its options to prevent that.
- `H` spreads load across jobs. The hashed value is derived from the job's full name, so it stays the same for a
  given job.
- Fire times missed while Jenkins was down are skipped. If Jenkins was running but could not check in time, for example
  because the machine was asleep, a single build makes up for all the fire times missed.
- Second-level precision depends on controller load. On a busy controller a build may be queued slightly after its
  scheduled second.
- An invalid schedule is rejected when the job is saved, and a Pipeline using one fails with the parse error. In a
  `config.xml` written by hand or posted to Jenkins, it is ignored with a warning in the Jenkins log.

## Building from source

Requires JDK 21 or newer.

```
./mvnw verify
```

On Windows, use `mvnw.cmd verify`. To start a local Jenkins with the plugin installed:

```
./mvnw hpi:run
```

## Issues and contributing

Report issues and propose changes through the plugin's GitHub repository. See the Jenkins
[contribution guidelines](https://github.com/jenkinsci/.github/blob/master/CONTRIBUTING.md).

## License

Licensed under the MIT License. See [LICENSE.md](LICENSE.md).
