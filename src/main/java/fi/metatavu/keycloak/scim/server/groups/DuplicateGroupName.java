package fi.metatavu.keycloak.scim.server.groups;

/**
 * Thrown when a PUT or PATCH would rename a group to a name that a sibling group already has.
 * Mapped to a 409 uniqueness error and fails the whole request.
 */
public class DuplicateGroupName extends Exception {

    private static final long serialVersionUID = 1L;

    public DuplicateGroupName(String displayName) {
        super("Group already exists: " + displayName);
    }
}
