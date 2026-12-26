package nz.co.jammehcow.jenkinsdiscord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.util.FormValidation;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

class CustomColorTest {

    private static final String INVALID_COLOR = "is not a valid color, expected the format #RRGGBB.";
    private static final Pattern COLOR = Pattern.compile("\"color\":(\\d+)");

    /** Colors of the embeds received by the fake Discord endpoint. */
    private final List<Integer> receivedColors = new CopyOnWriteArrayList<>();

    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private HttpServer server;
    private String url;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher matcher = COLOR.matcher(URLDecoder.decode(body, StandardCharsets.UTF_8));
            if (matcher.find()) {
                receivedColors.add(Integer.parseInt(matcher.group(1)));
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"#439FE0", "439FE0", "#439fe0", " #439FE0 "})
    void parsesHexColors(String color) {
        assertEquals(0x439FE0, DiscordWebhook.parseColor(color));
        assertEquals(FormValidation.Kind.OK, DiscordWebhook.checkColor(color).kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {"red", "#FFF", "#1234567", "#GGGGGG", "##123456", "-12345", "1681177"})
    void rejectsOtherColors(String color) {
        assertThrows(IllegalArgumentException.class, () -> DiscordWebhook.parseColor(color));
        assertEquals(FormValidation.Kind.ERROR, DiscordWebhook.checkColor(color).kind);
    }

    @Test
    void blankColorIsValid() {
        assertEquals(FormValidation.Kind.OK, DiscordWebhook.checkColor(null).kind);
        assertEquals(FormValidation.Kind.OK, DiscordWebhook.checkColor(" ").kind);
    }

    @ParameterizedTest
    @CsvSource({"SUCCESS,1", "UNSTABLE,2", "FAILURE,3", "ABORTED,4"})
    void pipelineUsesCustomColorForResult(String result, int expected) throws Exception {
        DiscordPipelineStep step = new DiscordPipelineStep(url);
        step.setResult(result);
        step.setSuccessColor("#000001");
        step.setUnstableColor("#000002");
        step.setFailureColor("#000003");
        step.setAbortedColor("#000004");
        run(step);
        assertEquals(List.of(expected), receivedColors);
    }

    @ParameterizedTest
    @CsvSource({"SUCCESS,1681177", "UNSTABLE,16776970", "FAILURE,11278871", "ABORTED,13487565"})
    void pipelineKeepsDefaultColors(String result, int expected) throws Exception {
        DiscordPipelineStep step = new DiscordPipelineStep(url);
        step.setResult(result);
        step.setSuccessColor("");
        assertNull(step.getSuccessColor());
        run(step);
        assertEquals(List.of(expected), receivedColors);
    }

    @Test
    void invalidColorFallsBackToDefaultAndWarns() throws Exception {
        DiscordPipelineStep step = new DiscordPipelineStep(url);
        step.setResult("SUCCESS");
        step.setSuccessColor("bogus");
        run(step);
        assertEquals(List.of(0x19A719), receivedColors);
        assertTrue(log.toString(StandardCharsets.UTF_8).contains("'bogus' is not a valid color"));
    }

    @Test
    @WithJenkins
    void freestyleUsesCustomColors(JenkinsRule j) throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.getPublishersList().add(publisher());

        for (Result result : List.of(Result.SUCCESS, Result.UNSTABLE, Result.FAILURE)) {
            project.getBuildersList().clear();
            project.getBuildersList().add(new MockBuilder(result));
            FreeStyleBuild build = project.scheduleBuild2(0).get();
            j.assertBuildStatus(result, build);
        }

        // Every build sends a start notification, which uses the success color, followed by its result
        assertEquals(List.of(1, 1, 1, 2, 1, 3), receivedColors);
    }

    @Test
    @WithJenkins
    void freestyleConfigRoundTrip(JenkinsRule j) throws Exception {
        WebhookPublisher before = publisher();
        before.setFailureColor(null);
        WebhookPublisher after = j.configRoundtrip(before);
        assertEquals("#000001", after.getSuccessColor());
        assertEquals("#000002", after.getUnstableColor());
        assertNull(after.getFailureColor());
    }

    /** The Snippet Generator uses the same model to turn a configured step into a script. */
    @Test
    @WithJenkins
    void pipelineStepRoundTrip(JenkinsRule j) throws Exception {
        DiscordPipelineStep before = new DiscordPipelineStep(url);
        before.setSuccessColor("#000001");
        before.setUnstableColor("#000002");
        before.setFailureColor("#000003");
        before.setAbortedColor("#000004");
        DescribableModel<DiscordPipelineStep> model = DescribableModel.of(DiscordPipelineStep.class);
        DiscordPipelineStep after = model.instantiate(model.uninstantiate2(before).toMap(), TaskListener.NULL);
        assertEquals("#000001", after.getSuccessColor());
        assertEquals("#000002", after.getUnstableColor());
        assertEquals("#000003", after.getFailureColor());
        assertEquals("#000004", after.getAbortedColor());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "WebhookPublisher/checkSuccessColor",
                "WebhookPublisher/checkUnstableColor",
                "WebhookPublisher/checkFailureColor",
                "DiscordPipelineStep/checkSuccessColor",
                "DiscordPipelineStep/checkUnstableColor",
                "DiscordPipelineStep/checkFailureColor",
                "DiscordPipelineStep/checkAbortedColor"
            })
    @WithJenkins
    void formValidation(String check, JenkinsRule j) throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("configurer", "reader")
                .grant(Item.CONFIGURE)
                .onItems(project)
                .to("configurer"));
        String global = "descriptorByName/nz.co.jammehcow.jenkinsdiscord." + check;
        String inJob = project.getUrl() + global;

        for (String path : List.of(global, inJob)) {
            assertTrue(validate(j, "admin", path, "red").contains(INVALID_COLOR), path);
            assertFalse(validate(j, "admin", path, "%23D50000").contains(INVALID_COLOR), path);
            assertFalse(validate(j, "reader", path, "red").contains(INVALID_COLOR), path);
        }
        assertTrue(validate(j, "configurer", inJob, "red").contains(INVALID_COLOR));
        assertFalse(validate(j, "configurer", global, "red").contains(INVALID_COLOR));

        try (JenkinsRule.WebClient client = j.createWebClient().login("admin")) {
            // Stapler does not route GET requests to @POST methods
            client.assertFails(inJob + "?value=red", 404);
        }
    }

    private static String validate(JenkinsRule j, String user, String path, String value) throws Exception {
        try (JenkinsRule.WebClient client = j.createWebClient().login(user)) {
            URL target = new URL(client.getContextPath() + path + "?value=" + value);
            WebRequest request = client.addCrumb(new WebRequest(target, HttpMethod.POST));
            return client.getPage(request).getWebResponse().getContentAsString();
        }
    }

    private WebhookPublisher publisher() {
        WebhookPublisher publisher = new WebhookPublisher(
                url, "", false, "", "", "", "", "", false, false, false, false, false, false, false, true, null);
        publisher.setSuccessColor("#000001");
        publisher.setUnstableColor("#000002");
        publisher.setFailureColor("#000003");
        return publisher;
    }

    private void run(DiscordPipelineStep step) throws Exception {
        DiscordPipelineStep.DiscordPipelineStepExecution execution =
                new DiscordPipelineStep.DiscordPipelineStepExecution();
        execution.step = step;
        execution.listener = new StreamTaskListener(log, StandardCharsets.UTF_8);
        execution.run();
    }
}
