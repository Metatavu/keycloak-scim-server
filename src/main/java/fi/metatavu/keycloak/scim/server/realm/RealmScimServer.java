package fi.metatavu.keycloak.scim.server.realm;

import fi.metatavu.keycloak.scim.server.AbstractScimServer;
import fi.metatavu.keycloak.scim.server.ScimErrors;
import fi.metatavu.keycloak.scim.server.config.ConfigurationError;
import fi.metatavu.keycloak.scim.server.attributes.AttributeSelection;
import fi.metatavu.keycloak.scim.server.filter.ScimFilter;
import fi.metatavu.keycloak.scim.server.groups.InvalidGroupMemberReference;
import fi.metatavu.keycloak.scim.server.groups.InvalidGroupPatchValue;
import fi.metatavu.keycloak.scim.server.groups.UnsupportedGroupPath;
import fi.metatavu.keycloak.scim.server.metadata.UserAttributes;
import fi.metatavu.keycloak.scim.server.model.User;
import fi.metatavu.keycloak.scim.server.patch.UnsupportedPatchOperation;
import fi.metatavu.keycloak.scim.server.users.ScimManagedUsers;
import fi.metatavu.keycloak.scim.server.users.ScimUserAdoption;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;
import java.util.Objects;
import org.jboss.logging.Logger;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

/**
 * SCIM server implementation for realms
 */
public class RealmScimServer extends AbstractScimServer<RealmScimContext> {

    private static final Logger logger = Logger.getLogger(RealmScimServer.class.getName());

    @Override
    public Response createUser(
        RealmScimContext scimContext,
        User createRequest
    ) {
        if (isBlank(createRequest.getUserName())) {
            logger.warn("Cannot create user: Missing userName");
            return ScimErrors.invalidValue("Missing userName");
        }

        // Only the configured identity provider is trusted to vouch for an account. Without an alias, a
        // realm with an untrusted provider (social login, self-registration) would let anyone pre-create
        // an account that SCIM then hands to the provisioned user, so adoption fails closed.
        String identityProviderAlias = scimContext.getConfig().getIdentityProviderAlias();
        UserModel adoptable = isBlank(identityProviderAlias) ? null : findAdoptableUser(
            scimContext,
            createRequest,
            identityProviderAlias::equals,
            user -> true
        );

        if (adoptable != null) {
            return adoptUser(scimContext, adoptable, createRequest);
        }

        Response conflict = validateCreateUserConflicts(scimContext, createRequest);
        if (conflict != null) {
            return conflict;
        }

        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);

        return executeUserOperation(() -> {
            User user = usersController.createUser(scimContext, userAttributes, createRequest);
            URI location = UriBuilder.fromPath("v2/Users/{id}").build(user.getId());
            return Response.created(location).entity(user).build();
        });
    }

    /**
     * Adopts an existing user created by an identity provider login: applies the create request
     * as an update, grants the scim-managed role and answers as a create would.
     *
     * @param scimContext SCIM context
     * @param adoptable user to adopt
     * @param createRequest create user request
     * @return 201 response with the adopted user
     */
    private Response adoptUser(RealmScimContext scimContext, UserModel adoptable, User createRequest) {
        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);

        return executeUserOperation(() -> {
            User user = usersController.updateUser(scimContext, userAttributes, adoptable, createRequest);
            ScimUserAdoption.completeAdoption(
                scimContext.getRealm(),
                adoptable,
                createRequest.getEmails() != null && !createRequest.getEmails().isEmpty()
            );
            URI location = UriBuilder.fromPath("v2/Users/{id}").build(user.getId());
            return Response.created(location).entity(user).build();
        });
    }

    @Override
    public Response updateUser(RealmScimContext scimContext, String userId, fi.metatavu.keycloak.scim.server.model.User updateRequest) {
        boolean emailAsUsername = scimContext.getConfig().getEmailAsUsername();
        KeycloakSession session = scimContext.getSession();

        if (isBlank(updateRequest.getUserName())) {
            logger.warn("Missing userName");
            return ScimErrors.invalidValue("Missing userName");
        }

        if (emailAsUsername && !isValidEmail(updateRequest.getUserName())) {
            logger.warn("Cannot update user: Invalid email format for userName");
            return ScimErrors.invalidValue("Invalid email format for userName");
        }

        if (emailAsUsername && updateRequest.getEmails() != null) {
            for (fi.metatavu.keycloak.scim.server.model.UserEmailsInner email : updateRequest.getEmails()) {
                if (!Objects.equals(email.getValue(), updateRequest.getUserName())) {
                    logger.warn("Conflicting email and userName when emailAsUsername is enabled");
                    return ScimErrors.invalidValue("Username and email must match when emailAsUsername is enabled");
                }
            }
        }

        RealmModel realm = scimContext.getRealm();
        UserModel user = findManagedUser(scimContext, userId);
        if (user == null) {
            logger.warn(String.format("User not found: %s", userId));
            return ScimErrors.notFound("User not found");
        }

        // Check if username is being changed to an already existing one
        UserModel existing;
        if (emailAsUsername) {
            existing = session.users().getUserByEmail(realm, updateRequest.getUserName());
        } else {
            existing = session.users().getUserByUsername(realm, updateRequest.getUserName());
        }

        if (existing != null && !existing.getId().equals(userId)) {
            logger.warn(String.format("User name already taken: %s", updateRequest.getUserName()));
            return ScimErrors.conflict("User name already taken");
        }

        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);

        return executeUserOperation(() -> {
            fi.metatavu.keycloak.scim.server.model.User result = usersController.updateUser(scimContext, userAttributes, user, updateRequest);
            return Response.ok(result).build();
        });
    }

    @Override
    public Response patchUser(RealmScimContext scimContext, String userId, fi.metatavu.keycloak.scim.server.model.PatchRequest patchRequest) {
        UserModel existing = findManagedUser(scimContext, userId);
        if (existing == null) {
            logger.warn(String.format("User not found: %s", userId));
            return ScimErrors.notFound("User not found");
        }

        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);

        return executeUserOperation(() -> {
            fi.metatavu.keycloak.scim.server.model.User result = usersController.patchUser(scimContext, userAttributes, existing, patchRequest);
            return Response.ok(result).build();
        });
    }

    @Override
    public Response listUsers(RealmScimContext scimContext, ScimFilter scimFilter, Integer firstResult, Integer maxResults) {
        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);

        fi.metatavu.keycloak.scim.server.model.UsersList usersList = usersController.listUsers(
            scimContext,
            scimFilter,
            userAttributes,
            firstResult,
            maxResults
        );

        return Response.ok(usersList).build();
    }

    @Override
    public Response findUser(RealmScimContext scimContext, String userId) {
        if (findManagedUser(scimContext, userId) == null) {
            logger.warn(String.format("User not found: %s", userId));
            return ScimErrors.notFound("User not found");
        }

        UserAttributes userAttributes = metadataController.getUserAttributes(scimContext);
        User user = usersController.findUser(scimContext, userAttributes, userId);
        if (user == null) {
            logger.warn(String.format("User not found: %s", userId));
            return ScimErrors.notFound("User not found");
        }

        return Response.ok(user).build();
    }

    @Override
    public Response deleteUser(RealmScimContext scimContext, String userId) {
        RealmModel realm = scimContext.getRealm();
        KeycloakSession session = scimContext.getSession();

        UserModel user = session.users().getUserById(realm, userId);
        if (user == null) {
            logger.warn(String.format("User not found: %s", userId));
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        if (!ScimManagedUsers.isManaged(scimContext, user)) {
            logger.warnf("Refusing to delete user %s: not managed by SCIM (scim.manage.all.users=%s)", userId, scimContext.getConfig().getManageAllUsers());
            return ScimErrors.forbidden("User is not managed by SCIM");
        }

        usersController.deleteUser(scimContext, user);

        return Response.noContent().build();
    }

    @Override
    public Response createGroup(RealmScimContext scimContext, fi.metatavu.keycloak.scim.server.model.Group createRequest) {
        // TODO: conflict check

        if (isBlank(createRequest.getDisplayName())) {
            logger.warn("Cannot create group: Missing displayName");
            return ScimErrors.invalidValue("Missing displayName");
        }

        fi.metatavu.keycloak.scim.server.model.Group created = groupsController.createGroup(scimContext, createRequest);
        URI location = UriBuilder.fromPath("v2/Groups/{id}").build(created.getId());

        return Response
                .created(location)
                .entity(created)
                .build();
    }

    @Override
    public Response listGroups(RealmScimContext scimContext, ScimFilter filter, int firstResult, int maxResults, AttributeSelection attributeSelection) {
        fi.metatavu.keycloak.scim.server.model.GroupsList groupList = groupsController.listGroups(scimContext, filter, firstResult, maxResults, attributeSelection);
        return Response.ok(groupList).build();
    }

    @Override
    public Response findGroup(RealmScimContext scimContext, String id, AttributeSelection attributeSelection) {
        fi.metatavu.keycloak.scim.server.model.Group group = groupsController.findGroup(scimContext, id, attributeSelection);
        if (group == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        return Response.ok(group).build();
    }

    @Override
    public Response updateGroup(RealmScimContext scimContext, String id, fi.metatavu.keycloak.scim.server.model.Group updateRequest) {
        KeycloakSession session = scimContext.getSession();

        GroupModel existing = session.groups().getGroupById(scimContext.getRealm(), id);
        if (existing == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        if (!id.equals(existing.getId())) {
            return ScimErrors.invalidValue("Group ID mismatch");
        }

        fi.metatavu.keycloak.scim.server.model.Group updated = groupsController.updateGroup(
            scimContext,
            existing,
            updateRequest
        );

        return Response.ok(updated).build();
    }

    @Override
    public Response patchGroup(RealmScimContext scimContext, String groupId, fi.metatavu.keycloak.scim.server.model.PatchRequest patchRequest, AttributeSelection attributeSelection) {
        KeycloakSession session = scimContext.getSession();

        GroupModel existing = session.groups().getGroupById(scimContext.getRealm(), groupId);
        if (existing == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        if (!groupId.equals(existing.getId())) {
            return ScimErrors.invalidValue("Group ID mismatch");
        }

        try {
            fi.metatavu.keycloak.scim.server.model.Group updated = groupsController.patchGroup(scimContext, existing, patchRequest, attributeSelection);

            // RFC 7644 §3.5.2: 204 No Content is a valid success response, and the
            // one Microsoft Entra ID asks for ("Returning a body with a list of all
            // the members isn't advisable"). A body is only produced — and only
            // required — when the client named the attributes it wants.
            if (updated == null) {
                return Response.noContent().build();
            }

            return Response.ok(updated).build();
        } catch (InvalidGroupMemberReference | InvalidGroupPatchValue e) {
            rollbackPatch(session);
            return ScimErrors.invalidValue(e.getMessage());
        } catch (UnsupportedGroupPath e) {
            rollbackPatch(session);
            return ScimErrors.invalidPath(e.getMessage() != null ? e.getMessage() : "Unsupported group path");
        } catch (UnsupportedPatchOperation e) {
            rollbackPatch(session);
            return ScimErrors.invalidSyntax("Unsupported patch operation");
        }
    }

    /**
     * Discards the changes made by the operations of a failed PATCH request.
     * <p>
     * RFC 7644 §3.5.2 requires a PATCH to be applied as a whole or not at all.
     * The error is returned as a Response rather than thrown, so without this
     * Keycloak would commit the operations that ran before the failing one.
     * Marking the transaction rollback-only makes Keycloak roll it back when
     * the request's session closes. No admin events are emitted for a failed
     * PATCH: GroupsController dispatches them only after every operation has
     * succeeded.
     *
     * @param session Keycloak session
     */
    private void rollbackPatch(KeycloakSession session) {
        session.getTransactionManager().setRollbackOnly();
    }

    @Override
    public Response deleteGroup(RealmScimContext scimContext, String id) {
        KeycloakSession session = scimContext.getSession();
        GroupModel group = session.groups().getGroupById(scimContext.getRealm(), id);
        if (group == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        groupsController.deleteGroup(scimContext, group);

        return Response.noContent().build();
    }

    /**
     * Returns SCIM context
     *
     * @param session Keycloak session
     * @return SCIM context
     */
    public RealmScimContext getScimContext(KeycloakSession session) {
        RealmModel realm = session.getContext().getRealm();
        if (realm == null) {
            throw new NotFoundException("Realm not found");
        }

        URI serverBaseUri = session.getContext().getUri().getBaseUri().resolve(String.format("realms/%s/scim/v2/", realm.getName()));
        RealmScimConfig config = new RealmScimConfig(realm);

        try {
            config.validateConfig();
        } catch (ConfigurationError e) {
            throw new InternalServerErrorException("Invalid SCIM configuration", e);
        }

        return new RealmScimContext(
            serverBaseUri,
            session,
            realm,
            config
        );
    }

    /**
     * Finds a user that is within the SCIM API's scope.
     *
     * Users that are not managed through SCIM (see {@link ScimManagedUsers}) are treated as if they
     * did not exist, so that GET, PUT and PATCH by id cannot reach users outside SCIM's scope.
     *
     * @param scimContext SCIM context
     * @param userId user ID
     * @return user, or null if the user does not exist or is not managed through SCIM
     */
    private UserModel findManagedUser(RealmScimContext scimContext, String userId) {
        UserModel user = scimContext.getSession().users().getUserById(scimContext.getRealm(), userId);
        if (user == null) {
            return null;
        }

        if (!ScimManagedUsers.isManaged(scimContext, user)) {
            logger.warnf("User %s is not managed by SCIM (scim.manage.all.users=%s), treating it as not found", userId, scimContext.getConfig().getManageAllUsers());
            return null;
        }

        return user;
    }

}
