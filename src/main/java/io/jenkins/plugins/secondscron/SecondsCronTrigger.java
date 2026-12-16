package io.jenkins.plugins.secondscron;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AperiodicWork;
import hudson.model.BuildableItem;
import hudson.model.Computer;
import hudson.model.Item;
import hudson.scheduler.Hash;
import hudson.triggers.TimerTrigger;
import hudson.triggers.Trigger;
import hudson.triggers.TriggerDescriptor;
import hudson.util.FormValidation;
import hudson.util.SequentialExecutionQueue;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.triggers.TriggeredItem;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/** Builds a job periodically on a cron schedule with a leading seconds field. */
public final class SecondsCronTrigger extends Trigger<BuildableItem> implements Runnable {

    private static final Logger LOGGER = Logger.getLogger(SecondsCronTrigger.class.getName());

    private final String schedule;

    private transient volatile Schedule parsedSchedule = Schedule.EMPTY;

    @DataBoundConstructor
    public SecondsCronTrigger(String schedule) {
        this.schedule = Util.fixNull(schedule);
        Schedule.parse(this.schedule, null);
    }

    private SecondsCronTrigger(SecondsCronTrigger stored) {
        this.schedule = Util.fixNull(stored.schedule);
    }

    public String getSchedule() {
        return schedule;
    }

    /**
     * Rebuilds the trigger from its schedule alone. The inherited {@code spec} is unused and usually missing from
     * hand-written XML, and the inherited implementation fails on a missing spec, which drops the trigger.
     * An invalid schedule still loads so that the job does; {@link #start} reports it.
     */
    @Override
    protected Object readResolve() {
        return new SecondsCronTrigger(this);
    }

    @Override
    public void start(BuildableItem item, boolean newInstance) {
        super.start(item, newInstance);
        try {
            parsedSchedule = Schedule.parse(schedule, Hash.from(item.getFullName()));
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, e, () -> "Ignoring the invalid seconds cron schedule of " + item.getFullName());
        }
    }

    @Override
    public void run() {
        BuildableItem item = job;
        if (item == null) {
            return;
        }
        try {
            item.scheduleBuild(0, new TimerTrigger.TimerTriggerCause());
        } catch (Throwable e) {
            LOGGER.log(Level.WARNING, e, () -> "Failed to run the seconds cron trigger of " + item.getFullName());
        }
    }

    /**
     * Checks the seconds triggers of all jobs at every full second, as core checks its cron triggers every minute.
     * Due triggers run on other threads, so a job that is slow to schedule holds up only itself.
     */
    @Extension
    public static final class Ticker extends AperiodicWork {

        private static final long MILLIS_PER_SECOND = 1000L;

        private final Executor dueTriggers = new SequentialExecutionQueue(Computer.threadPoolForRemoting);
        private long lastCheck = System.currentTimeMillis();

        @Override
        public long getRecurrencePeriod() {
            return MILLIS_PER_SECOND - System.currentTimeMillis() % MILLIS_PER_SECOND;
        }

        @Override
        public AperiodicWork getNewInstance() {
            return this;
        }

        @Override
        protected void doAperiodicRun() {
            long previousCheck = lastCheck;
            lastCheck = System.currentTimeMillis();
            Jenkins jenkins = Jenkins.get();
            try {
                for (TriggeredItem item : jenkins.allItems(TriggeredItem.class)) {
                    for (Trigger<?> trigger : item.getTriggers().values()) {
                        if (trigger instanceof SecondsCronTrigger secondsCron
                                && secondsCron.parsedSchedule.firesWithin(previousCheck, lastCheck)) {
                            dueTriggers.execute(secondsCron);
                        }
                    }
                }
            } catch (Throwable e) {
                // An exception leaving this method ends the ticking, which is only right once Jenkins is gone.
                LOGGER.log(Level.WARNING, "Failed to check the seconds cron triggers", e);
            }
        }
    }

    /** Describes the trigger and validates its schedule in the job configuration form. */
    @Extension
    @Symbol("secondsCron")
    public static final class DescriptorImpl extends TriggerDescriptor {

        private static final DateTimeFormatter RUN_TIME_FORMAT =
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.ROOT);

        @Override
        public boolean isApplicable(Item item) {
            return item instanceof BuildableItem;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.SecondsCronTrigger_DisplayName();
        }

        @POST
        public FormValidation doCheckSchedule(@QueryParameter String value, @AncestorInPath Item item) {
            if (item == null || !item.hasPermission(Item.CONFIGURE)) {
                return FormValidation.ok();
            }
            Schedule parsed;
            try {
                parsed = Schedule.parse(Util.fixNull(value), Hash.from(item.getFullName()));
            } catch (IllegalArgumentException e) {
                return FormValidation.error(e.getMessage());
            }
            if (parsed.isEmpty()) {
                return FormValidation.warning(Messages.SecondsCronTrigger_NoSchedules());
            }
            return describeNextRuns(parsed);
        }

        private static FormValidation describeNextRuns(Schedule parsed) {
            OptionalLong first = parsed.nextFireTimeAfter(System.currentTimeMillis());
            if (first.isEmpty()) {
                return FormValidation.warning(Messages.SecondsCronTrigger_RareOrImpossible());
            }
            ZoneId zone = parsed.getZone();
            String firstRun = format(first.getAsLong(), zone);
            OptionalLong second = parsed.nextFireTimeAfter(first.getAsLong());
            if (second.isEmpty()) {
                return FormValidation.ok(Messages.SecondsCronTrigger_NextRun(firstRun));
            }
            return FormValidation.ok(Messages.SecondsCronTrigger_NextRuns(firstRun, format(second.getAsLong(), zone)));
        }

        private static String format(long instant, ZoneId zone) {
            return RUN_TIME_FORMAT.format(Instant.ofEpochMilli(instant).atZone(zone));
        }
    }
}
