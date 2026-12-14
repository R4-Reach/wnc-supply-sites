package org.r4reach.auth.user;

import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.jdbi.v3.core.Jdbi;
import org.r4reach.auth.UserRole;
import org.r4reach.util.PhoneNumberUtil;
import org.r4reach.util.PiiCrypto;

/**
 * Keeps wss_user / wss_user_roles as the single source of truth for user roles. Site-management
 * flows call {@link #grantSiteManager} when a phone becomes a site contact so that person keeps
 * portal access without a manual whitelist step.
 *
 * <p>Grants only: nothing here revokes a role. Removing someone as a site contact does not drop
 * their role; an admin does that in the user-management UI.
 */
@Slf4j
public class UserRoleService {

  public static void grantSiteManager(Jdbi jdbi, String phone) {
    grantRole(jdbi, phone, UserRole.SITE_MANAGER);
  }

  /**
   * Ensures a (non-removed) wss_user exists for the phone and holds the given role. No-op for a
   * phone that is not a valid 10-digit number, matching the login/whitelist rules.
   */
  public static void grantRole(Jdbi jdbi, String phoneInput, UserRole role) {
    if (!PhoneNumberUtil.isValid(phoneInput)) {
      return;
    }
    String phone = PhoneNumberUtil.toCanonical(phoneInput);

    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(
                    """
                    insert into wss_user(phone_enc, phone_hmac)
                    values (:phoneEnc, :phoneHmac)
                    on conflict(phone_hmac) do nothing
                    """)
                .bind("phoneEnc", PiiCrypto.encrypt(phone))
                .bind("phoneHmac", PiiCrypto.blindIndex(phone))
                .execute());

    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(
                    """
                    insert into wss_user_roles(wss_user_id, wss_user_role_id)
                    values(
                      (select id from wss_user where phone_hmac = :phoneHmac),
                      (select id from wss_user_role where name = :role))
                    on conflict (wss_user_id, wss_user_role_id) do nothing
                    """)
                .bind("phoneHmac", PiiCrypto.blindIndex(phone))
                .bind("role", role.name())
                .execute());
  }

  /** Returns all roles explicitly granted to the user with {@code phoneInput}. */
  public static List<UserRole> fetchRolesForPhone(Jdbi jdbi, String phoneInput) {
    if (!PhoneNumberUtil.isValid(phoneInput)) {
      return List.of();
    }
    String phone = PhoneNumberUtil.toCanonical(phoneInput);
    List<String> roleNames =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery(
                        """
                        select role.name
                        from wss_user wu
                        join wss_user_roles wur on wur.wss_user_id = wu.id
                        join wss_user_role role on role.id = wur.wss_user_role_id
                        where wu.phone_hmac = :phoneHmac
                        """)
                    .bind("phoneHmac", PiiCrypto.blindIndex(phone))
                    .mapTo(String.class)
                    .list());
    return roleNames.stream().map(UserRole::valueOf).toList();
  }
}
