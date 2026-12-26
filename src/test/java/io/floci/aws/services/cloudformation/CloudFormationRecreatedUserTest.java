package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.RecreatedIamUser;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.assertReportedDeleted;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stack;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * The real stack engine over an {@code AWS::IAM::User} that someone deleted and created again under
 * the same name: its resource is reported deleted, and the new user stays as it is.
 */
class CloudFormationRecreatedUserTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String TEMPLATE = """
            {"Resources": {"User": {"Type": "AWS::IAM::User", "Properties": {
              "UserName": "app-user", "ManagedPolicyArns": ["%s"]}}}}
            """.formatted(READ_ONLY);

    private final IamService iam =
            spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", EMPTY_POLICY_DOCUMENT));
    private final CloudFormationService cfn = CloudFormationServiceFixture.create(new IamUserCfnProvisioner(iam));

    @Test
    void stackDeleteDeletesTheUserTheStackCreated() throws Exception {
        Stack stack = createStack();

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        assertThrows(AwsException.class, () -> iam.getUser("app-user"));
        assertEquals("DELETE_COMPLETE", stack.getStatus());
    }

    @Test
    void stackDeleteLeavesTheNewUserAlone() throws Exception {
        Stack stack = createStack();
        assertEquals("CREATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        RecreatedIamUser recreated = RecreatedIamUser.replace(iam, "app-user");

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        recreated.assertUntouched();
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertReportedDeleted(stack, "User");
    }

    @Test
    void updateThatDropsTheUserLeavesTheNewUserAlone() throws Exception {
        Stack stack = createStack();
        RecreatedIamUser recreated = RecreatedIamUser.replace(iam, "app-user");

        deploy(cfn, "recreated-user", "UPDATE",
                TEMPLATE.replace("\"User\":", "\"Other\":").replace("app-user", "other-user"));

        recreated.assertUntouched();
        assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertReportedDeleted(stack, "User");
    }

    @Test
    void rollbackOfAFailedCreateLeavesTheNewUserAlone() throws Exception {
        AtomicReference<RecreatedIamUser> recreated = new AtomicReference<>();
        doAnswer(call -> {
            recreated.set(RecreatedIamUser.replace(iam, "app-user"));
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).doCallRealMethod().when(iam).attachUserPolicy("app-user", READ_ONLY);

        Stack stack = createStack();

        recreated.get().assertUntouched();
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertReportedDeleted(stack, "User");
    }

    private Stack createStack() throws Exception {
        deploy(cfn, "recreated-user", "CREATE", TEMPLATE);
        return stack(cfn, "recreated-user");
    }
}
