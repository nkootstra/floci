package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.ConflictException;
import software.amazon.awssdk.services.apigatewayv2.model.GetStageResponse;
import software.amazon.awssdk.services.apigatewayv2.model.ProtocolType;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Stage names the API already has and deployments it does not have, through the SDK and as JSON 1.1. */
@QuarkusTest
class ApiGatewayV2CreateStageIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource(value = ProtocolType.class, names = {"HTTP", "WEBSOCKET"})
    void aNameTheApiHasIsAConflictAndItsStageIsKept(ProtocolType protocolType) {
        try (ApiGatewayV2Client client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client, protocolType);
            try {
                client.createStage(r -> r.apiId(apiId).stageName("prod").description("original").autoDeploy(true)
                        .stageVariables(Map.of("color", "blue")));
                GetStageResponse before = client.getStage(r -> r.apiId(apiId).stageName("prod"));

                ConflictException conflict = assertThrows(ConflictException.class, () -> client.createStage(r -> r
                        .apiId(apiId).stageName("prod").description("duplicate")
                        .stageVariables(Map.of("color", "red"))));

                assertEquals(409, conflict.statusCode());
                assertEquals("ConflictException", conflict.awsErrorDetails().errorCode());
                assertEquals("Stage already exists", conflict.awsErrorDetails().errorMessage());
                GetStageResponse after = client.getStage(r -> r.apiId(apiId).stageName("prod"));
                assertTrue(before.equalsBySdkFields(after), () -> before + " became " + after);
            } finally {
                client.deleteApi(r -> r.apiId(apiId));
            }
        }
    }

    @Test
    void json11RefusesTheNameToo() {
        try (ApiGatewayV2Client client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client, ProtocolType.HTTP);
            try {
                client.createStage(r -> r.apiId(apiId).stageName("prod").description("original"));

                RestAssuredJsonUtils.awsAction("AmazonApiGatewayV2", "CreateStage", """
                                {"ApiId":"%s","StageName":"prod","Description":"duplicate"}
                                """.formatted(apiId)).then().statusCode(409)
                        .body("__type", containsString("ConflictException"))
                        .body("message", equalTo("Stage already exists"));

                assertEquals("original", client.getStage(r -> r.apiId(apiId).stageName("prod")).description());
            } finally {
                client.deleteApi(r -> r.apiId(apiId));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProtocolType.class, names = {"HTTP", "WEBSOCKET"})
    void aDeploymentTheApiDoesNotHaveIsABadRequestForCreateStageAndUpdateStage(ProtocolType protocolType) {
        try (ApiGatewayV2Client client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client, protocolType);
            try {
                String deploymentId = client.createDeployment(r -> r.apiId(apiId)).deploymentId();

                assertNoSuchDeployment(() -> client.createStage(r -> r.apiId(apiId).stageName("prod")
                        .deploymentId("nonexistent12345")));
                assertEquals(List.of(), client.getStages(r -> r.apiId(apiId)).items());

                client.createStage(r -> r.apiId(apiId).stageName("prod").deploymentId(deploymentId));
                GetStageResponse before = client.getStage(r -> r.apiId(apiId).stageName("prod"));
                assertNoSuchDeployment(() -> client.updateStage(r -> r.apiId(apiId).stageName("prod")
                        .description("changed").deploymentId("nonexistent12345")));
                GetStageResponse after = client.getStage(r -> r.apiId(apiId).stageName("prod"));
                assertTrue(before.equalsBySdkFields(after), () -> before + " became " + after);
            } finally {
                client.deleteApi(r -> r.apiId(apiId));
            }
        }
    }

    @Test
    void json11RefusesAMissingDeploymentToo() {
        try (ApiGatewayV2Client client = client(ACCOUNT, Region.US_EAST_1)) {
            String apiId = api(client, ProtocolType.HTTP);
            try {
                client.createStage(r -> r.apiId(apiId).stageName("prod"));

                for (String[] call : new String[][] {{"CreateStage", "beta"}, {"UpdateStage", "prod"}}) {
                    RestAssuredJsonUtils.awsAction("AmazonApiGatewayV2", call[0], """
                                    {"ApiId":"%s","StageName":"%s","DeploymentId":"nonexistent12345"}
                                    """.formatted(apiId, call[1])).then().statusCode(400)
                            .body("__type", containsString("BadRequestException"))
                            .body("message", equalTo("Deployment id does not exist"));
                }

                assertEquals(1, client.getStages(r -> r.apiId(apiId)).items().size());
                assertNull(client.getStage(r -> r.apiId(apiId).stageName("prod")).deploymentId());
            } finally {
                client.deleteApi(r -> r.apiId(apiId));
            }
        }
    }

    private static void assertNoSuchDeployment(Executable call) {
        assertAwsError("BadRequestException", 400, "Deployment id does not exist", call);
    }

    @Test
    void theNameIsFreeOnTheApisOfAnotherAccountAndRegion() {
        try (ApiGatewayV2Client client = client(ACCOUNT, Region.US_EAST_1);
             ApiGatewayV2Client otherRegion = client(ACCOUNT, Region.EU_WEST_1);
             ApiGatewayV2Client otherAccount = client("222233334444", Region.US_EAST_1)) {
            createAndDeleteProd(client, () -> createAndDeleteProd(client, () ->
                    createAndDeleteProd(otherRegion, () -> createAndDeleteProd(otherAccount, () -> { }))));
        }
    }

    /** Makes an API with a {@code prod} stage, runs {@code whileItExists} and deletes the API. */
    private static void createAndDeleteProd(ApiGatewayV2Client client, Runnable whileItExists) {
        String apiId = api(client, ProtocolType.HTTP);
        try {
            assertEquals("prod", client.createStage(r -> r.apiId(apiId).stageName("prod")).stageName());
            whileItExists.run();
        } finally {
            client.deleteApi(r -> r.apiId(apiId));
        }
    }

    private static String api(ApiGatewayV2Client client, ProtocolType protocolType) {
        return client.createApi(r -> r.name("create-stage").protocolType(protocolType)
                .routeSelectionExpression(protocolType == ProtocolType.WEBSOCKET ? "$request.body.action" : null))
                .apiId();
    }

    private static ApiGatewayV2Client client(String account, Region region) {
        return AwsTestClients.create(ApiGatewayV2Client.builder(), account, region);
    }
}
