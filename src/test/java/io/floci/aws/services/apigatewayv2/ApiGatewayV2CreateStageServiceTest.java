package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.floci.aws.services.apigateway.ApiGatewayServiceFixture.assertNoSuchDeployment;
import static io.floci.aws.services.apigateway.ApiGatewayServiceFixture.assertStageExists;
import static io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture.deploy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A stage name is taken once per API: CreateStage refuses a second one and leaves the first as it was.
 * CreateStage and UpdateStage take only a deployment the API has.
 */
class ApiGatewayV2CreateStageServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final ApiGatewayV2Service apis =
            ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "WEBSOCKET"})
    void aNameTheApiHasIsRefusedAndItsStageKept(String protocolType) {
        String apiId = api(protocolType);
        String deploymentId = deploy(apis, REGION, apiId);
        Stage first = apis.createStage(REGION, apiId, Map.of("stageName", "prod", "description", "original",
                "deploymentId", deploymentId, "autoDeploy", true, "stageVariables", Map.of("color", "blue"),
                "tags", Map.of("team", "blue")));
        long created = first.getCreatedDate();
        long updated = first.getLastUpdatedDate();

        assertStageExists(() -> apis.createStage(REGION, apiId, Map.of(
                "stageName", "prod", "description", "duplicate", "deploymentId", deploy(apis, REGION, apiId),
                "stageVariables", Map.of("color", "red"), "tags", Map.of("team", "red"))));

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals("original", kept.getDescription());
        assertEquals(deploymentId, kept.getDeploymentId());
        assertEquals(true, kept.isAutoDeploy());
        assertEquals(Map.of("color", "blue"), kept.getStageVariables());
        assertEquals(Map.of("team", "blue"), kept.getTags());
        assertEquals(created, kept.getCreatedDate());
        assertEquals(updated, kept.getLastUpdatedDate());
    }

    @Test
    void theStageQuickCreateMadeIsRefusedToo() {
        String apiId = apis.createApi(REGION, Map.of("name", "quick", "protocolType", "HTTP",
                "target", "https://example.com")).getApiId();

        assertStageExists(() -> apis.createStage(REGION, apiId,
                Map.of("stageName", "$default", "description", "duplicate")));

        assertEquals(true, apis.getStage(REGION, apiId, "$default").isAutoDeploy());
        assertNull(apis.getStage(REGION, apiId, "$default").getDescription());
    }

    @Test
    void theNameIsFreeOnAnotherApiInAnotherCaseAndAfterADelete() {
        String apiId = api("HTTP");
        apis.createStage(REGION, apiId, Map.of("stageName", "$default"));

        apis.createStage(REGION, api("HTTP"), Map.of("stageName", "$default"));
        apis.createStage(REGION, apiId, Map.of("stageName", "$Default"));
        apis.deleteStage(REGION, apiId, "$default");
        apis.createStage(REGION, apiId, Map.of("stageName", "$default", "description", "again"));

        assertEquals("again", apis.getStage(REGION, apiId, "$default").getDescription());
        assertEquals(2, apis.getStages(REGION, apiId).size());
    }

    @Test
    void onlyOneOfTheCreatesAtTheSameTimeWins() throws InterruptedException {
        String apiId = api("HTTP");

        StartGate.Results<Stage> results = StartGate.runConcurrently(16, i -> apis.createStage(REGION, apiId,
                Map.of("stageName", "prod", "description", "create " + i)));

        List<Stage> winners = results.values().stream().filter(Objects::nonNull).toList();
        assertEquals(1, winners.size());
        assertEquals(15, results.errors().size());
        results.errors().forEach(error -> assertStageExists(() -> {
            throw error;
        }));
        assertEquals(winners.getFirst().getDescription(), apis.getStage(REGION, apiId, "prod").getDescription());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "WEBSOCKET"})
    void aDeploymentTheApiDoesNotHaveIsRefusedAndNoStageIsMade(String protocolType) {
        String apiId = api(protocolType);

        for (String missing : missingDeployments(apiId, protocolType)) {
            assertNoSuchDeployment(() -> apis.createStage(REGION, apiId,
                    Map.of("stageName", "prod", "deploymentId", missing)));
        }

        assertEquals(List.of(), apis.getStages(REGION, apiId));
        String deploymentId = deploy(apis, REGION, apiId);
        assertEquals(deploymentId, apis.createStage(REGION, apiId,
                Map.of("stageName", "prod", "deploymentId", deploymentId)).getDeploymentId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "WEBSOCKET"})
    void anUpdateToADeploymentTheApiDoesNotHaveIsRefusedAndChangesNothing(String protocolType) {
        String apiId = api(protocolType);
        String deploymentId = deploy(apis, REGION, apiId);
        Stage created = apis.createStage(REGION, apiId, Map.of("stageName", "prod", "description", "original",
                "deploymentId", deploymentId));
        long updated = created.getLastUpdatedDate();

        for (String missing : missingDeployments(apiId, protocolType)) {
            assertNoSuchDeployment(() -> apis.updateStage(REGION, apiId, "prod",
                    Map.of("description", "changed", "autoDeploy", true, "deploymentId", missing)));
        }

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals(deploymentId, kept.getDeploymentId());
        assertEquals("original", kept.getDescription());
        assertEquals(false, kept.isAutoDeploy());
        assertEquals(updated, kept.getLastUpdatedDate());
        String next = deploy(apis, REGION, apiId);
        assertEquals(next, apis.updateStage(REGION, apiId, "prod", Map.of("deploymentId", next)).getDeploymentId());
    }

    @Test
    void aStageWhoseDeploymentIsGoneTakesAnUpdateThatKeepsIt() {
        String apiId = api("HTTP");
        String gone = deploy(apis, REGION, apiId);
        apis.createStage(REGION, apiId, Map.of("stageName", "prod", "deploymentId", gone));
        apis.deleteDeployment(REGION, apiId, gone);

        apis.updateStage(REGION, apiId, "prod", Map.of("description", "omitted"));
        assertEquals("omitted", apis.getStage(REGION, apiId, "prod").getDescription());
        apis.updateStage(REGION, apiId, "prod", Map.of("description", "repeated", "deploymentId", gone));

        Stage kept = apis.getStage(REGION, apiId, "prod");
        assertEquals("repeated", kept.getDescription());
        assertEquals(gone, kept.getDeploymentId());
    }

    /** An id never minted, a deleted deployment, and one of another API and of another Region. */
    private List<String> missingDeployments(String apiId, String protocolType) {
        String deleted = deploy(apis, REGION, apiId);
        apis.deleteDeployment(REGION, apiId, deleted);
        return List.of("nonexistent12345", deleted, deploy(apis, REGION, api(protocolType)),
                deploy(apis, "eu-west-1", api("eu-west-1", protocolType)));
    }

    private String api(String protocolType) {
        return api(REGION, protocolType);
    }

    private String api(String region, String protocolType) {
        return apis.createApi(region, Map.of("name", "stages", "protocolType", protocolType,
                "routeSelectionExpression", "$request.body.action")).getApiId();
    }
}
