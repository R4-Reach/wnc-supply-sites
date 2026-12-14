package org.r4reach.admin;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.jdbi.v3.core.Jdbi;
import org.r4reach.admin.user.UserAdminDao;
import org.r4reach.auth.LoggedInAdvice;
import org.r4reach.auth.UserRole;
import org.r4reach.dispatch.DispatchDao;
import org.r4reach.manage.ManageSiteDao;
import org.r4reach.util.PhoneNumberUtil;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Data-admin tools for permanently deleting users, sites, and drivers. Mirrors the typed-identifier
 * lookup & confirmation workflow used for deleting deliveries, gated to {@link
 * UserRole#DATA_ADMIN}.
 */
@Slf4j
@Controller
@AllArgsConstructor
public class AdminDeleteController {

  public static final String PATH_DELETE_USERS = "/admin/delete-users";
  public static final String PATH_DELETE_USERS_SUBMIT = "/admin/delete-users/delete";
  public static final String PATH_DELETE_SITES = "/admin/delete-sites";
  public static final String PATH_DELETE_SITES_SUBMIT = "/admin/delete-sites/delete";
  public static final String PATH_DELETE_DRIVERS = "/admin/delete-drivers";
  public static final String PATH_DELETE_DRIVERS_SUBMIT = "/admin/delete-drivers/delete";

  private final Jdbi jdbi;

  // --- Delete Users ---

  @GetMapping(PATH_DELETE_USERS)
  ModelAndView deleteUsersPage(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @ModelAttribute(LoggedInAdvice.USER_PHONE) String currentUserPhone,
      @RequestParam(required = false) String query,
      @RequestParam(required = false) Integer deletedCount,
      @RequestParam(required = false) String deletedItems) {
    if (!UserRole.isDataAdmin(roles)) {
      return new ModelAndView("redirect:/");
    }

    String errorMessage = "";
    String missingMessage = "";
    List<List<String>> rows = List.of();
    String confirmedValues = "";
    boolean blocked = false;

    if (query != null) {
      ParsedValues<String> parsed = parsePhoneNumbers(query);
      if (parsed.getErrorMessage() != null) {
        errorMessage = parsed.getErrorMessage();
      } else {
        List<UserAdminDao.UserData> found =
            UserAdminDao.fetchUsersByPhones(jdbi, parsed.getValues());
        Set<String> foundPhones =
            found.stream().map(UserAdminDao.UserData::getPhone).collect(Collectors.toSet());
        List<String> missing =
            parsed.getValues().stream().filter(p -> !foundPhones.contains(p)).toList();
        if (!missing.isEmpty()) {
          missingMessage = "No user found for: " + String.join(", ", missing);
        }

        String selfCanonical = canonicalOrNull(currentUserPhone);
        if (selfCanonical != null && foundPhones.contains(selfCanonical)) {
          errorMessage = "You cannot delete your own user account while logged in.";
          blocked = true;
        }

        if (!found.isEmpty()) {
          Map<Long, List<String>> rolesByUserId =
              UserAdminDao.fetchAllUserRoles(jdbi).stream()
                  .collect(
                      Collectors.groupingBy(
                          UserAdminDao.UserRoleRow::getUserId,
                          Collectors.mapping(
                              UserAdminDao.UserRoleRow::getRoleName, Collectors.toList())));
          rows =
              found.stream()
                  .map(
                      u -> {
                        List<String> held = rolesByUserId.getOrDefault(u.getId(), List.of());
                        String rolesLabel = held.isEmpty() ? "None" : String.join(", ", held);
                        return List.of(
                            blankDash(u.getName()),
                            u.getPhone(),
                            u.isRemoved() ? "Deactivated" : "Active",
                            rolesLabel);
                      })
                  .toList();
          confirmedValues =
              found.stream().map(UserAdminDao.UserData::getPhone).collect(Collectors.joining(","));
        }
      }
    }

    return renderDeletePage(
        "Delete Users",
        PATH_DELETE_USERS,
        PATH_DELETE_USERS_SUBMIT,
        "Phone numbers",
        "Enter one or more user phone numbers separated by commas (for example:"
            + " 828-555-0101, 828-555-0102). You will review the matched users before"
            + " anything is removed.",
        "e.g. 828-555-0101, 828-555-0102",
        query,
        "user",
        "users",
        formatDeletedMessage(deletedCount, deletedItems, "user", "users", ""),
        errorMessage,
        missingMessage,
        "This permanently deletes the user account(s) below along with their roles, site"
            + " memberships, login tokens, and any driver profile, and unlinks them from"
            + " sites/deliveries. This cannot be undone.",
        List.of("Name", "Phone", "Status", "Roles"),
        rows,
        confirmedValues,
        blocked);
  }

  @PostMapping(PATH_DELETE_USERS_SUBMIT)
  ModelAndView deleteUsers(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @ModelAttribute(LoggedInAdvice.USER_PHONE) String currentUserPhone,
      @RequestParam(required = false) String confirmedValues) {
    if (!UserRole.isDataAdmin(roles)) {
      log.warn("Unauthorized delete-users attempt, roles: {}", roles);
      return new ModelAndView("redirect:/");
    }
    ParsedValues<String> parsed = parsePhoneNumbers(confirmedValues);
    if (parsed.getErrorMessage() != null || parsed.getValues().isEmpty()) {
      return new ModelAndView("redirect:" + PATH_DELETE_USERS);
    }
    String selfCanonical = canonicalOrNull(currentUserPhone);
    if (selfCanonical != null && parsed.getValues().contains(selfCanonical)) {
      return new ModelAndView("redirect:" + PATH_DELETE_USERS + "?query=" + encode(selfCanonical));
    }

    int deleted = UserAdminDao.deleteUsersByPhones(jdbi, parsed.getValues());
    log.info("Data admin permanently deleted {} user(s)", deleted);
    String itemsParam = String.join(",", parsed.getValues());
    return new ModelAndView(
        "redirect:"
            + PATH_DELETE_USERS
            + "?deletedCount="
            + deleted
            + "&deletedItems="
            + encode(itemsParam));
  }

  // --- Delete Drivers ---

  @GetMapping(PATH_DELETE_DRIVERS)
  ModelAndView deleteDriversPage(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String query,
      @RequestParam(required = false) Integer deletedCount,
      @RequestParam(required = false) String deletedItems) {
    if (!UserRole.isDataAdmin(roles)) {
      return new ModelAndView("redirect:/");
    }

    String errorMessage = "";
    String missingMessage = "";
    List<List<String>> rows = List.of();
    String confirmedValues = "";

    if (query != null) {
      ParsedValues<String> parsed = parsePhoneNumbers(query);
      if (parsed.getErrorMessage() != null) {
        errorMessage = parsed.getErrorMessage();
      } else {
        List<DispatchDao.DriverRow> found =
            DispatchDao.fetchDriversByPhones(jdbi, parsed.getValues());
        Set<String> foundPhones =
            found.stream().map(DispatchDao.DriverRow::getPhone).collect(Collectors.toSet());
        List<String> missing =
            parsed.getValues().stream().filter(p -> !foundPhones.contains(p)).toList();
        if (!missing.isEmpty()) {
          missingMessage = "No driver found for: " + String.join(", ", missing);
        }
        if (!found.isEmpty()) {
          rows =
              found.stream()
                  .map(
                      d ->
                          List.of(
                              blankDash(d.getFullName()),
                              d.getPhone(),
                              blankDash(d.getLocation()),
                              blankDash(d.getVehicleTypeName()),
                              blankDash(d.getAvailability()),
                              d.isActive() ? "Active" : "Inactive"))
                  .toList();
          confirmedValues =
              found.stream().map(DispatchDao.DriverRow::getPhone).collect(Collectors.joining(","));
        }
      }
    }

    return renderDeletePage(
        "Delete Drivers",
        PATH_DELETE_DRIVERS,
        PATH_DELETE_DRIVERS_SUBMIT,
        "Driver phone numbers",
        "Enter one or more driver phone numbers separated by commas (for example:"
            + " 828-555-1201, 336-555-1202). You will review the matched drivers before"
            + " anything is removed.",
        "e.g. 828-555-1201, 336-555-1202",
        query,
        "driver",
        "drivers",
        formatDeletedMessage(deletedCount, deletedItems, "driver", "drivers", ""),
        errorMessage,
        missingMessage,
        "This permanently removes the driver profile(s) and revokes their DRIVER role, while"
            + " keeping their underlying user login and any other roles intact. This cannot be"
            + " undone.",
        List.of("Name", "Phone", "Location", "Vehicle Type", "Availability", "Status"),
        rows,
        confirmedValues,
        false);
  }

  @PostMapping(PATH_DELETE_DRIVERS_SUBMIT)
  ModelAndView deleteDrivers(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String confirmedValues) {
    if (!UserRole.isDataAdmin(roles)) {
      log.warn("Unauthorized delete-drivers attempt, roles: {}", roles);
      return new ModelAndView("redirect:/");
    }
    ParsedValues<String> parsed = parsePhoneNumbers(confirmedValues);
    if (parsed.getErrorMessage() != null || parsed.getValues().isEmpty()) {
      return new ModelAndView("redirect:" + PATH_DELETE_DRIVERS);
    }

    int deleted = DispatchDao.deleteDriversByPhones(jdbi, parsed.getValues());
    log.info("Data admin removed {} driver profile(s)", deleted);
    String itemsParam = String.join(",", parsed.getValues());
    return new ModelAndView(
        "redirect:"
            + PATH_DELETE_DRIVERS
            + "?deletedCount="
            + deleted
            + "&deletedItems="
            + encode(itemsParam));
  }

  // --- Delete Sites ---

  @GetMapping(PATH_DELETE_SITES)
  ModelAndView deleteSitesPage(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String query,
      @RequestParam(required = false) Integer deletedCount,
      @RequestParam(required = false) String deletedItems) {
    if (!UserRole.isDataAdmin(roles)) {
      return new ModelAndView("redirect:/");
    }

    String errorMessage = "";
    String missingMessage = "";
    List<List<String>> rows = List.of();
    String confirmedValues = "";
    boolean blocked = false;

    if (query != null) {
      ParsedValues<Long> parsed = parseNumericIds(query, "site ID");
      if (parsed.getErrorMessage() != null) {
        errorMessage = parsed.getErrorMessage();
      } else {
        List<ManageSiteDao.SiteDeletePreview> found =
            ManageSiteDao.fetchSitesForDeletion(jdbi, parsed.getValues());
        Set<Long> foundIds =
            found.stream().map(ManageSiteDao.SiteDeletePreview::getId).collect(Collectors.toSet());
        List<Long> missing =
            parsed.getValues().stream().filter(id -> !foundIds.contains(id)).toList();
        if (!missing.isEmpty()) {
          String missingJoined =
              missing.stream().map(id -> "#" + id).collect(Collectors.joining(", "));
          missingMessage = "No site found for: " + missingJoined;
        }

        List<Long> allBlocking =
            found.stream()
                .flatMap(site -> site.getBlockingDeliveryNumbers().stream())
                .distinct()
                .sorted()
                .toList();
        if (!allBlocking.isEmpty()) {
          blocked = true;
          String deliveryList =
              allBlocking.stream().map(Object::toString).collect(Collectors.joining(", "));
          errorMessage =
              "Cannot delete while active deliveries still reference a selected site. Delete"
                  + " those deliveries first under Delete Deliveries: "
                  + deliveryList;
        }

        if (!found.isEmpty()) {
          rows =
              found.stream()
                  .map(
                      s -> {
                        String deliveriesLabel =
                            s.getBlockingDeliveryNumbers().isEmpty()
                                ? "None"
                                : s.getBlockingDeliveryNumbers().stream()
                                    .map(Object::toString)
                                    .collect(Collectors.joining(", "));
                        return List.of(
                            "#" + s.getId(),
                            s.getName(),
                            s.getCounty() + ", " + s.getState(),
                            s.getSiteType(),
                            s.isActive() ? "Active" : "Inactive",
                            deliveriesLabel);
                      })
                  .toList();
          confirmedValues =
              found.stream().map(s -> Long.toString(s.getId())).collect(Collectors.joining(","));
        }
      }
    }

    return renderDeletePage(
        "Delete Sites",
        PATH_DELETE_SITES,
        PATH_DELETE_SITES_SUBMIT,
        "Site IDs",
        "Enter one or more numeric site IDs separated by commas (the id= or siteId= number"
            + " in the site URL, for example: 12, 15). Sites with active deliveries cannot be"
            + " deleted until those deliveries are finished or removed.",
        "e.g. 12, 15",
        query,
        "site",
        "sites",
        formatDeletedMessage(deletedCount, deletedItems, "site", "sites", "#"),
        errorMessage,
        missingMessage,
        "This permanently deletes the site(s) below along with their inventory, audits,"
            + " distance-matrix entries, and manager assignments (finished deliveries keep"
            + " their site name text). This cannot be undone.",
        List.of("Site ID", "Name", "Location", "Type", "Status", "Active Deliveries"),
        rows,
        confirmedValues,
        blocked);
  }

  @PostMapping(PATH_DELETE_SITES_SUBMIT)
  ModelAndView deleteSites(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String confirmedValues) {
    if (!UserRole.isDataAdmin(roles)) {
      log.warn("Unauthorized delete-sites attempt, roles: {}", roles);
      return new ModelAndView("redirect:/");
    }
    ParsedValues<Long> parsed = parseNumericIds(confirmedValues, "site ID");
    if (parsed.getErrorMessage() != null || parsed.getValues().isEmpty()) {
      return new ModelAndView("redirect:" + PATH_DELETE_SITES);
    }

    String itemsParam =
        parsed.getValues().stream().map(Object::toString).collect(Collectors.joining(","));
    ManageSiteDao.SiteDeleteResult result =
        ManageSiteDao.deleteSitesByIds(jdbi, parsed.getValues());
    if (!result.getBlockingDeliveryNumbers().isEmpty()) {
      return new ModelAndView("redirect:" + PATH_DELETE_SITES + "?query=" + encode(itemsParam));
    }

    log.info("Data admin permanently deleted {} site(s): {}", result.getDeletedCount(), itemsParam);
    return new ModelAndView(
        "redirect:"
            + PATH_DELETE_SITES
            + "?deletedCount="
            + result.getDeletedCount()
            + "&deletedItems="
            + encode(itemsParam));
  }

  // --- Shared helpers & parsers ---

  private static ModelAndView renderDeletePage(
      String pageTitle,
      String lookupAction,
      String deleteAction,
      String inputLabel,
      String inputHint,
      String placeholder,
      String queryInput,
      String nounSingular,
      String nounPlural,
      String deletedMessage,
      String errorMessage,
      String missingMessage,
      String dangerNote,
      List<String> headers,
      List<List<String>> rows,
      String confirmedValues,
      boolean blocked) {
    boolean hasMatches = !rows.isEmpty();
    String countLabel = rows.size() + " " + (rows.size() == 1 ? nounSingular : nounPlural);
    List<Map<String, Object>> rowModels =
        rows.stream().map(cells -> Map.<String, Object>of("cells", cells)).toList();

    Map<String, Object> model =
        Map.ofEntries(
            Map.entry("pageTitle", pageTitle),
            Map.entry("lookupAction", lookupAction),
            Map.entry("deleteAction", deleteAction),
            Map.entry("inputLabel", inputLabel),
            Map.entry("inputHint", inputHint),
            Map.entry("placeholder", placeholder),
            Map.entry("queryInput", queryInput == null ? "" : queryInput.trim()),
            Map.entry("deletedMessage", deletedMessage),
            Map.entry("errorMessage", errorMessage),
            Map.entry("missingMessage", missingMessage),
            Map.entry("dangerNote", dangerNote),
            Map.entry("headers", headers),
            Map.entry("rows", rowModels),
            Map.entry("hasMatches", hasMatches),
            Map.entry("canConfirmDelete", hasMatches && !blocked),
            Map.entry("confirmedValues", confirmedValues),
            Map.entry("matchCountLabel", countLabel));
    return new ModelAndView("admin/delete-records", model);
  }

  static ParsedValues<String> parsePhoneNumbers(String rawInput) {
    if (rawInput == null || rawInput.isBlank()) {
      return new ParsedValues<>(List.of(), "Enter at least one phone number.");
    }
    Set<String> unique = new LinkedHashSet<>();
    List<String> invalid = new ArrayList<>();
    for (String part : rawInput.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (!PhoneNumberUtil.isValid(trimmed)) {
        invalid.add(trimmed);
      } else {
        unique.add(PhoneNumberUtil.toCanonical(trimmed));
      }
    }
    if (!invalid.isEmpty()) {
      return new ParsedValues<>(
          List.of(),
          "Invalid phone number(s): "
              + String.join(", ", invalid)
              + ". Enter 10-digit (or 1+10-digit) phone numbers separated by commas.");
    }
    if (unique.isEmpty()) {
      return new ParsedValues<>(List.of(), "Enter at least one phone number.");
    }
    return new ParsedValues<>(List.copyOf(unique), null);
  }

  static ParsedValues<Long> parseNumericIds(String rawInput, String label) {
    if (rawInput == null || rawInput.isBlank()) {
      return new ParsedValues<>(List.of(), "Enter at least one " + label + ".");
    }
    Set<Long> unique = new LinkedHashSet<>();
    List<String> invalid = new ArrayList<>();
    for (String part : rawInput.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      if (trimmed.startsWith("#")) {
        trimmed = trimmed.substring(1).trim();
      }
      if (trimmed.isEmpty()) {
        invalid.add(part.trim());
        continue;
      }
      try {
        unique.add(Long.parseLong(trimmed));
      } catch (NumberFormatException e) {
        invalid.add(part.trim());
      }
    }
    if (!invalid.isEmpty()) {
      return new ParsedValues<>(
          List.of(),
          "Invalid "
              + label
              + "(s): "
              + String.join(", ", invalid)
              + ". Enter whole numbers separated by commas.");
    }
    if (unique.isEmpty()) {
      return new ParsedValues<>(List.of(), "Enter at least one " + label + ".");
    }
    return new ParsedValues<>(List.copyOf(unique), null);
  }

  private static String formatDeletedMessage(
      Integer deletedCount,
      String deletedItems,
      String nounSingular,
      String nounPlural,
      String prefix) {
    if (deletedCount == null) {
      return "";
    }
    if (deletedCount == 0) {
      return "No matching " + nounPlural + " were deleted.";
    }
    String suffix = "";
    if (deletedItems != null && !deletedItems.isBlank()) {
      String formatted =
          List.of(deletedItems.split(",")).stream()
              .map(String::trim)
              .filter(s -> !s.isEmpty())
              .map(s -> prefix + s)
              .collect(Collectors.joining(", "));
      if (!formatted.isEmpty()) {
        suffix = " (" + formatted + ")";
      }
    }
    return "Permanently deleted "
        + deletedCount
        + " "
        + (deletedCount == 1 ? nounSingular : nounPlural)
        + suffix
        + ".";
  }

  private static String canonicalOrNull(String phone) {
    return phone != null && PhoneNumberUtil.isValid(phone)
        ? PhoneNumberUtil.toCanonical(phone)
        : null;
  }

  private static String blankDash(String value) {
    return Optional.ofNullable(value).filter(s -> !s.isBlank()).orElse("—");
  }

  private static String encode(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
  }

  @Value
  static class ParsedValues<T> {
    List<T> values;
    String errorMessage;
  }
}
