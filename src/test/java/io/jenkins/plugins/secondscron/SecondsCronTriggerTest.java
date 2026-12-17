package io.jenkins.plugins.secondscron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.ExtensionList;
import hudson.model.Action;
import hudson.model.BuildableItem;
import hudson.model.CauseAction;
import hudson.model.Computer;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Queue;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.triggers.TimerTrigger;
import hudson.triggers.Trigger;
import hudson.triggers.TriggerDescriptor;
import hudson.util.FormValidation;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import javax.xml.transform.stream.StreamSource;
import jenkins.model.Jenkins;
import jenkins.model.ParameterizedJobMixIn;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

@WithJenkins
class SecondsCronTriggerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(20);
    private static final Duration QUIET_OBSERVATION = Duration.ofSeconds(7);
    private static final Duration CHECK_IN_PROGRESS_ALLOWANCE = Duration.ofMillis(500);
    private static final String EVERY_SECOND = "* * * * * *";
    private static final String EVERY_OTHER_SECOND_HASHED = "H/2 * * * * *";
    private static final String INVALID_SCHEDULE = "61 * * * * *";
    private static final String JOB_HASHED_TO_ODD_SECONDS = "odd-seconds";
    private static final String UNSCHEDULABLE_JOB = "unschedulable";
    private static final int MORE_JOBS_THAN_TIMER_THREADS = 12;
    private static final int MISSED_SLOT_ALLOWANCE = 2;
    private static final int PIPELINE_FIRES = 10;
    private static final int FIRES_BEFORE_DELETION = 5;
    private static final int HTTP_INTERNAL_SERVER_ERROR = 500;
    private static final long MILLIS_PER_SECOND = 1000L;
    private static final String FREESTYLE_CONFIG_WITH_TRIGGER = """
            <?xml version='1.1' encoding='UTF-8'?>
            <project>
              <builders/>
              <publishers/>
              <buildWrappers/>
              <triggers>
                %s
              </triggers>
            </project>
            """;

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @AfterEach
    void stopEveryJob() throws Exception {
        for (ParameterizedJobMixIn.ParameterizedJob<?, ?> job :
                j.jenkins.allItems(ParameterizedJobMixIn.ParameterizedJob.class)) {
            job.makeDisabled(true);
        }
        j.waitUntilNoActivity();
        for (Item item : List.copyOf(j.jenkins.getItems())) {
            item.delete();
        }
    }

    @Test
    void configRoundTripKeepsTheSchedule() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.addTrigger(new SecondsCronTrigger("30 0 12 * * *"));

        j.configRoundtrip(project);

        SecondsCronTrigger trigger = project.getTrigger(SecondsCronTrigger.class);
        assertNotNull(trigger);
        assertEquals("30 0 12 * * *", trigger.getSchedule());
        assertTrue(project.getConfigFile().asString().contains("<schedule>30 0 12 * * *</schedule>"));
    }

    @Test
    void firesTimerBuildsUntilTheTriggerIsRemoved() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = startedTrigger(project, EVERY_SECOND);

        FreeStyleBuild build = j.waitForCompletion(project.getLastBuild());
        assertNotNull(build.getCause(TimerTrigger.TimerTriggerCause.class));

        awaitNextFire(project);
        project.removeTrigger(trigger.getDescriptor());

        assertNoFurtherFires(project);
    }

    @Test
    void triggerRemovedThroughConfigXmlStopsFiring() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        startedTrigger(project, EVERY_SECOND);
        String configWithoutTriggers =
                j.createFreeStyleProject().getConfigFile().asString();

        awaitNextFire(project);
        project.updateByXml(new StreamSource(new StringReader(configWithoutTriggers)));

        assertNull(project.getTrigger(SecondsCronTrigger.class));
        assertNoFurtherFires(project);
    }

    @Test
    void triggerRemovedThroughTheConfigurationFormStopsFiring() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = startedTrigger(project, EVERY_SECOND);
        HtmlForm form = configForm(project);
        HtmlCheckBoxInput enabled = form.getInputByName(trigger.getDescriptor().getJsonSafeClassName());
        enabled.setChecked(false);

        awaitNextFire(project);
        j.submit(form);

        assertNull(project.getTrigger(SecondsCronTrigger.class));
        assertNoFurtherFires(project);
    }

    @Test
    void failedConfigurationSaveKeepsTheTriggerFiring() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = startedTrigger(project, EVERY_SECOND);
        HtmlForm form = configForm(project);
        form.getTextAreaByName("_.schedule").setText("not a schedule");

        HtmlPage response = j.submit(form);
        long saveFailedAt = System.currentTimeMillis();

        assertEquals(HTTP_INTERNAL_SERVER_ERROR, response.getWebResponse().getStatusCode());
        assertSame(trigger, project.getTrigger(SecondsCronTrigger.class));
        assertTrue(project.getConfigFile().asString().contains("<schedule>" + EVERY_SECOND + "</schedule>"));
        Thread.sleep(QUIET_OBSERVATION.toMillis());
        assertFiresInEverySecondSince(project, saveFailedAt);
        assertNoSlotFiredTwice(project);
    }

    @Test
    void changedScheduleReplacesTheOldScheduleWithoutDoubleFiring() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject(JOB_HASHED_TO_ODD_SECONDS);
        startedTrigger(project, EVERY_SECOND);
        HtmlForm form = configForm(project);
        form.getTextAreaByName("_.schedule").setText(EVERY_OTHER_SECOND_HASHED);

        j.submit(form);
        long savedAt = System.currentTimeMillis();
        Thread.sleep(QUIET_OBSERVATION.toMillis());

        assertEquals(
                EVERY_OTHER_SECOND_HASHED,
                project.getTrigger(SecondsCronTrigger.class).getSchedule());
        List<Long> firesAfterSave =
                firesOf(project).stream().filter(fire -> fire >= savedAt).toList();
        assertTrue(firesAfterSave.size() >= 2, firesAfterSave + " fired after the save");
        assertTrue(
                firesAfterSave.stream().allMatch(fire -> secondOfMinute(fire) % 2 == 1),
                firesAfterSave + " include a fire of the old schedule");
        assertNoSlotFiredTwice(project);
    }

    @Test
    void selfTriggeringPipelineFiresOncePerScheduledSecond() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "self-triggering");
        job.setDefinition(new CpsFlowDefinition("""
                properties([pipelineTriggers([secondsCron('%s')])])
                echo 'built'
                """.formatted(EVERY_SECOND), true));

        j.buildAndAssertSuccess(job);
        awaitCondition(() -> firesOf(job).size() >= PIPELINE_FIRES);
        job.setDisabled(true);
        j.waitUntilNoActivity();

        assertTrue(job.getLastBuild().getNumber() > PIPELINE_FIRES / 2, "the Pipeline kept replacing its trigger");
        List<Long> fires = firesOf(job);
        long spannedSeconds = (fires.get(fires.size() - 1) - fires.get(0)) / MILLIS_PER_SECOND + 1;
        assertTrue(
                fires.size() >= spannedSeconds - MISSED_SLOT_ALLOWANCE,
                fires.size() + " fires in " + spannedSeconds + " seconds");
        assertNoSlotFiredTwice(job);
    }

    @Test
    void deletingTheJobStopsTheTrigger() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        long startedAt = System.currentTimeMillis();
        startedTrigger(project, EVERY_SECOND);
        awaitCondition(() -> firesOf(project).size() >= FIRES_BEFORE_DELETION);
        assertFiresInEverySecondSince(project, startedAt);

        project.delete();

        assertNoFurtherFires(project);
    }

    @Test
    void checkThatRunsIntoTheNextSecondIsFollowedByAnotherAtOnce() throws Exception {
        SecondsCronTrigger.Ticker ticker = new SecondsCronTrigger.Ticker();
        long secondOfTheCheck = System.currentTimeMillis() / MILLIS_PER_SECOND;

        awaitCondition(() -> System.currentTimeMillis() / MILLIS_PER_SECOND > secondOfTheCheck);

        assertEquals(1, ticker.getRecurrencePeriod());
    }

    @Test
    void newTriggerIsNotDueForTimesBeforeItWasAdded() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = triggerOnlyTheTestChecks(project);
        long now = System.currentTimeMillis();

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            trigger.check(now, now, executor);
        }

        assertEquals(0, firesOf(project).size());
    }

    @Test
    void fireTimeWithoutAFreeThreadIsMadeUpFor() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = triggerOnlyTheTestChecks(project);
        ExecutorService outOfThreads = Executors.newCachedThreadPool(task -> {
            throw new OutOfMemoryError("unable to create native thread");
        });
        long now = System.currentTimeMillis();

        assertThrows(OutOfMemoryError.class, () -> trigger.check(now - MILLIS_PER_SECOND, now, outOfThreads));
        trigger.check(now, now, Computer.threadPoolForRemoting);

        awaitCondition(() -> firesOf(project).size() == 1);
    }

    @Test
    void fireTimesDuringASlowRunAreMadeUpForByOneRun() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        SecondsCronTrigger trigger = triggerOnlyTheTestChecks(project);
        CountDownLatch slowness = new CountDownLatch(1);
        ExecutorService slowExecutor = Executors.newSingleThreadExecutor();
        slowExecutor.submit(() -> slowness.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
        long now = System.currentTimeMillis();

        trigger.check(now - MILLIS_PER_SECOND, now, slowExecutor);
        trigger.check(now, now + MILLIS_PER_SECOND, slowExecutor);
        trigger.check(now + MILLIS_PER_SECOND, now + 2 * MILLIS_PER_SECOND, slowExecutor);
        slowness.countDown();
        slowExecutor.submit(() -> {}).get();
        assertEquals(1, firesOf(project).size());

        trigger.check(now + 2 * MILLIS_PER_SECOND, now + 2 * MILLIS_PER_SECOND, slowExecutor);
        slowExecutor.close();
        assertEquals(2, firesOf(project).size());
    }

    @Test
    void jobsThatAreSlowToScheduleAndFailHoldUpOnlyThemselves() throws Exception {
        try (LogRecorder log = new LogRecorder()
                .record(SecondsCronTrigger.class, Level.WARNING)
                .capture(10)) {
            for (int index = 0; index < MORE_JOBS_THAN_TIMER_THREADS; index++) {
                FreeStyleProject unschedulable = j.createFreeStyleProject(UNSCHEDULABLE_JOB + index);
                unschedulable.addProperty(new ParametersDefinitionProperty(new UnavailableParameter()));
                SecondsCronTrigger failingTrigger = new SecondsCronTrigger(EVERY_SECOND);
                unschedulable.addTrigger(failingTrigger);
                failingTrigger.start(unschedulable, true);
            }
            FreeStyleProject schedulable = j.createFreeStyleProject();

            startedTrigger(schedulable, EVERY_SECOND);
            long firingSince = System.currentTimeMillis();
            Thread.sleep(QUIET_OBSERVATION.toMillis());

            assertFiresInEverySecondSince(schedulable, firingSince);
            assertEquals(MORE_JOBS_THAN_TIMER_THREADS, UnavailableParameter.MOST_LOOKUPS_AT_ONCE.get());
            assertTrue(
                    log.getMessages().stream().anyMatch(message -> message.contains(UNSCHEDULABLE_JOB)),
                    log.getMessages().toString());
        }
    }

    @Test
    void triggerWithoutSpecLoadsFromXmlAndFires() throws Exception {
        FreeStyleProject project = projectFromXml(triggerXml("<schedule>" + EVERY_SECOND + "</schedule>"));

        SecondsCronTrigger trigger = project.getTrigger(SecondsCronTrigger.class);
        assertNotNull(trigger);
        assertEquals(EVERY_SECOND, trigger.getSchedule());
        awaitCondition(() -> !firesOf(project).isEmpty());
        project.save();
        String saved = project.getConfigFile().asString();
        assertTrue(saved.contains("<spec></spec>"), saved);
        assertTrue(saved.contains("<schedule>" + EVERY_SECOND + "</schedule>"), saved);
    }

    @Test
    void triggerWithoutSpecAndWithAnInvalidScheduleLoadsAndStaysIdle() throws Exception {
        try (LogRecorder log = new LogRecorder()
                .record(SecondsCronTrigger.class, Level.WARNING)
                .capture(10)) {
            FreeStyleProject project = projectFromXml(triggerXml("<schedule>not a schedule</schedule>"));

            SecondsCronTrigger trigger = project.getTrigger(SecondsCronTrigger.class);
            assertNotNull(trigger);
            assertEquals("not a schedule", trigger.getSchedule());
            assertTrue(
                    log.getMessages().stream().anyMatch(message -> message.contains("invalid seconds cron schedule")),
                    log.getMessages().toString());
            Thread.sleep(QUIET_OBSERVATION.toMillis());
            assertEquals(List.of(), firesOf(project));
        }
    }

    @Test
    void triggerWithoutSpecOrScheduleLoadsWithAnEmptySchedule() throws Exception {
        FreeStyleProject project = projectFromXml(triggerXml(""));

        SecondsCronTrigger trigger = project.getTrigger(SecondsCronTrigger.class);
        assertNotNull(trigger);
        assertEquals("", trigger.getSchedule());
        project.save();
        assertTrue(project.getConfigFile().asString().contains("<schedule></schedule>"));
    }

    @Test
    void reloadingFromDiskHandsTheScheduleToTheReloadedJob() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject("reloaded");
        startedTrigger(project, EVERY_SECOND);
        project.addTrigger(new SlowStartingTrigger());

        long reloadStartedAt = System.currentTimeMillis();
        j.jenkins.reload();
        FreeStyleProject reloaded = j.jenkins.getItemByFullName("reloaded", FreeStyleProject.class);
        Thread.sleep(QUIET_OBSERVATION.toMillis());

        assertNotSame(project, reloaded);
        assertFiresInEverySecondSince(reloaded, reloadStartedAt);
        assertNoSlotFiredTwice(reloaded);
    }

    @Test
    void fireTimeThatPassesWhileTheJobIsUpdatedIsMadeUpFor() throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.addTrigger(new SlowStartingTrigger());
        ZonedDateTime duringTheUpdate = ZonedDateTime.now().plus(SlowStartingTrigger.START_DURATION.minusSeconds(1));
        SecondsCronTrigger trigger =
                new SecondsCronTrigger(duringTheUpdate.getSecond() + " " + duringTheUpdate.getMinute() + " * * * *");
        trigger.start(project, true);
        project.addTrigger(trigger);

        project.updateByXml(
                new StreamSource(new StringReader(project.getConfigFile().asString())));

        awaitCondition(() -> !firesOf(project).isEmpty());
    }

    @Test
    void constructorRejectsAnInvalidSchedule() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> new SecondsCronTrigger("H * * * *"));

        assertTrue(e.getMessage().contains("Expected 6 fields"), e.getMessage());
    }

    @Test
    void formValidationReportsNextRunsWarningsAndErrors() throws Exception {
        SecondsCronTrigger.DescriptorImpl descriptor =
                j.jenkins.getDescriptorByType(SecondsCronTrigger.DescriptorImpl.class);
        FreeStyleProject project = j.createFreeStyleProject();

        FormValidation ok = descriptor.doCheckSchedule("H/10 * * * * *", project);
        assertEquals(FormValidation.Kind.OK, ok.kind);
        assertTrue(ok.getMessage().contains(" and then at "), ok.getMessage());
        assertNotEquals(
                descriptor
                        .doCheckSchedule("H H H * * *", j.createFreeStyleProject())
                        .getMessage(),
                descriptor.doCheckSchedule("H H H * * *", project).getMessage());

        assertEquals(FormValidation.Kind.WARNING, descriptor.doCheckSchedule("", project).kind);
        assertEquals(FormValidation.Kind.WARNING, descriptor.doCheckSchedule("# only a comment", project).kind);
        assertEquals(FormValidation.Kind.WARNING, descriptor.doCheckSchedule("0 0 0 31 2 *", project).kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckSchedule(INVALID_SCHEDULE, project).kind);
        assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckSchedule("H * * * *", project).kind);
    }

    @Test
    void formValidationAnswersOnlyUsersWhoCanConfigureTheJob() throws Exception {
        SecondsCronTrigger.DescriptorImpl descriptor =
                j.jenkins.getDescriptorByType(SecondsCronTrigger.DescriptorImpl.class);
        FreeStyleProject project = j.createFreeStyleProject();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader", "editor")
                .grant(Item.CONFIGURE)
                .everywhere()
                .to("editor"));

        try (ACLContext reader = ACL.as(User.getOrCreateByIdOrFullName("reader"))) {
            assertSame(FormValidation.ok(), descriptor.doCheckSchedule(INVALID_SCHEDULE, project));
        }
        try (ACLContext editor = ACL.as(User.getOrCreateByIdOrFullName("editor"))) {
            assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckSchedule(INVALID_SCHEDULE, project).kind);
            assertSame(FormValidation.ok(), descriptor.doCheckSchedule(INVALID_SCHEDULE, null));
        }
    }

    @Test
    void declarativePipelineRegistersTheTrigger() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "declarative");
        job.setDefinition(new CpsFlowDefinition("""
                pipeline {
                    agent none
                    triggers {
                        secondsCron('30 0 12 * * *')
                    }
                    stages {
                        stage('build') {
                            steps {
                                echo 'built'
                            }
                        }
                    }
                }
                """, true));

        j.buildAndAssertSuccess(job);

        SecondsCronTrigger trigger = job.getTriggers().values().stream()
                .filter(SecondsCronTrigger.class::isInstance)
                .map(SecondsCronTrigger.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals("30 0 12 * * *", trigger.getSchedule());
    }

    private static SecondsCronTrigger startedTrigger(FreeStyleProject project, String schedule) throws Exception {
        SecondsCronTrigger trigger = new SecondsCronTrigger(schedule);
        project.addTrigger(trigger);
        trigger.start(project, true);
        awaitCondition(() -> project.getLastBuild() != null);
        return trigger;
    }

    private static SecondsCronTrigger triggerOnlyTheTestChecks(FreeStyleProject project) {
        SecondsCronTrigger trigger = new SecondsCronTrigger(EVERY_SECOND);
        trigger.start(project, true);
        return trigger;
    }

    private HtmlForm configForm(FreeStyleProject project) throws Exception {
        JenkinsRule.WebClient webClient = j.createWebClient();
        webClient.setThrowExceptionOnFailingStatusCode(false);
        webClient.getOptions().setPrintContentOnFailingStatusCode(false);
        return webClient.getPage(project, "configure").getFormByName("config");
    }

    private FreeStyleProject projectFromXml(String trigger) throws Exception {
        byte[] config = FREESTYLE_CONFIG_WITH_TRIGGER.formatted(trigger).getBytes(StandardCharsets.UTF_8);
        return (FreeStyleProject) j.jenkins.createProjectFromXML("from-xml", new ByteArrayInputStream(config));
    }

    private static String triggerXml(String content) {
        return "<io.jenkins.plugins.secondscron.SecondsCronTrigger>" + content
                + "</io.jenkins.plugins.secondscron.SecondsCronTrigger>";
    }

    private static void awaitNextFire(Item job) throws InterruptedException {
        int firesSoFar = firesOf(job).size();
        awaitCondition(() -> firesOf(job).size() > firesSoFar);
    }

    private static void assertNoFurtherFires(Item job) throws InterruptedException {
        long stoppedAt = System.currentTimeMillis();
        Thread.sleep(QUIET_OBSERVATION.toMillis());

        long latestFireOfACheckBeforeTheStop = stoppedAt + CHECK_IN_PROGRESS_ALLOWANCE.toMillis();
        List<Long> laterFires = firesOf(job).stream()
                .filter(fire -> fire > latestFireOfACheckBeforeTheStop)
                .toList();
        assertEquals(List.of(), laterFires);
    }

    private static void assertFiresInEverySecondSince(Item job, long since) {
        long observedSeconds = (System.currentTimeMillis() - since) / MILLIS_PER_SECOND;
        long fires = firesOf(job).stream().filter(fire -> fire >= since).count();
        assertTrue(
                fires >= observedSeconds - MISSED_SLOT_ALLOWANCE, fires + " fires in " + observedSeconds + " seconds");
    }

    private static void assertNoSlotFiredTwice(Item job) {
        List<Long> seconds =
                firesOf(job).stream().map(fire -> fire / MILLIS_PER_SECOND).toList();
        assertEquals(seconds.stream().distinct().count(), seconds.size(), "fire seconds " + seconds);
    }

    private static int secondOfMinute(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).getSecond();
    }

    private static List<Long> firesOf(Item job) {
        return ExtensionList.lookupSingleton(TimerFireRecorder.class).firesOf(job);
    }

    private static void awaitCondition(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timed out after " + TIMEOUT);
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
    }

    /**
     * Records the time of every timer build request, including requests the queue folds into a waiting build.
     * Checks on these times assume that a request reaches the queue within the second it was due.
     */
    @TestExtension
    public static final class TimerFireRecorder extends Queue.QueueDecisionHandler {

        private final Map<String, List<Long>> fires = new ConcurrentHashMap<>();

        @Override
        public boolean shouldSchedule(Queue.Task task, List<Action> actions) {
            if (task instanceof Item item && isTimerRequest(actions)) {
                fires.computeIfAbsent(item.getFullName(), name -> new CopyOnWriteArrayList<>())
                        .add(System.currentTimeMillis());
            }
            return true;
        }

        List<Long> firesOf(Item job) {
            return List.copyOf(fires.getOrDefault(job.getFullName(), List.of()));
        }

        private static boolean isTimerRequest(List<Action> actions) {
            return actions.stream()
                    .filter(CauseAction.class::isInstance)
                    .map(CauseAction.class::cast)
                    .anyMatch(action -> action.findCause(TimerTrigger.TimerTriggerCause.class) != null);
        }
    }

    /** Looks up its default value for a while and then fails, as a parameter that asks a remote server might. */
    public static final class UnavailableParameter extends StringParameterDefinition {

        private static final Duration LOOKUP_DURATION = Duration.ofSeconds(4);
        private static final AtomicInteger LOOKUPS_IN_PROGRESS = new AtomicInteger();
        private static final AtomicInteger MOST_LOOKUPS_AT_ONCE = new AtomicInteger();

        @DataBoundConstructor
        public UnavailableParameter() {
            super("unavailable", "");
        }

        @Override
        public StringParameterValue getDefaultParameterValue() {
            MOST_LOOKUPS_AT_ONCE.accumulateAndGet(LOOKUPS_IN_PROGRESS.incrementAndGet(), Math::max);
            try {
                Thread.sleep(LOOKUP_DURATION.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                LOOKUPS_IN_PROGRESS.decrementAndGet();
            }
            throw new Error("The server is unavailable");
        }

        @TestExtension("jobsThatAreSlowToScheduleAndFailHoldUpOnlyThemselves")
        public static final class DescriptorImpl extends StringParameterDefinition.DescriptorImpl {}
    }

    /** Stands in for a job whose loading takes long, by starting slowly after the seconds cron trigger. */
    public static final class SlowStartingTrigger extends Trigger<BuildableItem> {

        private static final Duration START_DURATION = Duration.ofSeconds(4);

        @DataBoundConstructor
        public SlowStartingTrigger() {}

        @Override
        public void start(BuildableItem item, boolean newInstance) {
            super.start(item, newInstance);
            try {
                Thread.sleep(START_DURATION.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @TestExtension({
            "reloadingFromDiskHandsTheScheduleToTheReloadedJob",
            "fireTimeThatPassesWhileTheJobIsUpdatedIsMadeUpFor"
        })
        public static final class DescriptorImpl extends TriggerDescriptor {

            @Override
            public boolean isApplicable(Item item) {
                return item instanceof BuildableItem;
            }
        }
    }
}
