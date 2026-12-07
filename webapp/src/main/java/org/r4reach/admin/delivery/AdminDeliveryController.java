package org.r4reach.admin.delivery;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
import org.r4reach.auth.LoggedInAdvice;
import org.r4reach.auth.UserRole;
import org.r4reach.delivery.Delivery;
import org.r4reach.delivery.DeliveryDao;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Data-admin tool to permanently delete deliveries (for test runs or bad production data).
 * Requires typing the target delivery number(s) comma-separated, reviewing the matched deliveries,
 * and explicitly confirming deletion. Gated to {@link UserRole#DATA_ADMIN}.
 */
@Slf4j
@Controller
@AllArgsConstructor
public class AdminDeliveryController {

  public static final String PATH_ADMIN_DELIVERIES = "/admin/deliveries";
  public static final String PATH_ADMIN_DELIVERIES_DELETE = "/admin/deliveries/delete";

  private final Jdbi jdbi;

  @GetMapping(PATH_ADMIN_DELIVERIES)
  ModelAndView deleteDeliveriesPage(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String numbers,
      @RequestParam(required = false) Integer deletedCount,
      @RequestParam(required = false) String deletedNumbers) {
    if (!UserRole.isDataAdmin(roles)) {
      return new ModelAndView("redirect:/");
    }

    Map<String, Object> model = new HashMap<>();
    model.put("numbersInput", numbers == null ? "" : numbers.trim());
    model.put("deletedMessage", formatDeletedMessage(deletedCount, deletedNumbers));
    model.put("errorMessage", "");
    model.put("missingMessage", "");
    model.put("hasMatches", false);
    model.put("matches", List.of());
    model.put("confirmedNumbers", "");
    model.put("matchCountLabel", "");

    if (numbers != null) {
      ParseResult parsed = parseDeliveryNumbers(numbers);
      if (parsed.getErrorMessage() != null) {
        model.put("errorMessage", parsed.getErrorMessage());
      } else {
        List<Delivery> found =
            DeliveryDao.fetchDeliveriesByNumbers(jdbi, parsed.getNumbers()).stream()
                .sorted(Comparator.comparingLong(Delivery::getDeliveryNumber))
                .toList();
        Set<Long> foundSet =
            found.stream().map(Delivery::getDeliveryNumber).collect(Collectors.toSet());
        List<Long> missing =
            parsed.getNumbers().stream().filter(num -> !foundSet.contains(num)).toList();

        if (!missing.isEmpty()) {
          String missingJoined =
              missing.stream().map(num -> "#" + num).collect(Collectors.joining(", "));
          model.put("missingMessage", "No delivery found for: " + missingJoined);
        }

        if (!found.isEmpty()) {
          List<DeliveryPreviewRow> rows = found.stream().map(DeliveryPreviewRow::from).toList();
          String confirmed =
              found.stream()
                  .map(d -> Long.toString(d.getDeliveryNumber()))
                  .collect(Collectors.joining(","));
          model.put("hasMatches", true);
          model.put("matches", rows);
          model.put("confirmedNumbers", confirmed);
          model.put(
              "matchCountLabel",
              rows.size() + (rows.size() == 1 ? " delivery" : " deliveries"));
        }
      }
    }

    return new ModelAndView("admin/delete-deliveries", model);
  }

  @PostMapping(PATH_ADMIN_DELIVERIES_DELETE)
  ModelAndView deleteDeliveries(
      @ModelAttribute(LoggedInAdvice.USER_ROLES) List<UserRole> roles,
      @RequestParam(required = false) String confirmedNumbers) {
    if (!UserRole.isDataAdmin(roles)) {
      log.warn("Unauthorized delete-deliveries attempt, roles: {}", roles);
      return new ModelAndView("redirect:/");
    }

    ParseResult parsed = parseDeliveryNumbers(confirmedNumbers);
    if (parsed.getErrorMessage() != null || parsed.getNumbers().isEmpty()) {
      return new ModelAndView("redirect:" + PATH_ADMIN_DELIVERIES);
    }

    int deleted = DeliveryDao.deleteDeliveriesByNumbers(jdbi, parsed.getNumbers());
    log.info("Data admin permanently deleted {} delivery(ies): {}", deleted, parsed.getNumbers());
    String numbersParam =
        parsed.getNumbers().stream().map(Object::toString).collect(Collectors.joining(","));
    return new ModelAndView(
        "redirect:"
            + PATH_ADMIN_DELIVERIES
            + "?deletedCount="
            + deleted
            + "&deletedNumbers="
            + encode(numbersParam));
  }

  /**
   * Parses a comma-separated list of delivery numbers (accepting optional {@code #} prefixes and
   * whitespace, deduplicated in input order). Returns either an error message or the parsed list.
   */
  static ParseResult parseDeliveryNumbers(String rawInput) {
    if (rawInput == null || rawInput.isBlank()) {
      return new ParseResult(List.of(), "Enter at least one delivery number.");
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
      return new ParseResult(
          List.of(),
          "Invalid delivery number(s): "
              + String.join(", ", invalid)
              + ". Enter whole numbers separated by commas.");
    }
    if (unique.isEmpty()) {
      return new ParseResult(List.of(), "Enter at least one delivery number.");
    }
    return new ParseResult(List.copyOf(unique), null);
  }

  private static String formatDeletedMessage(Integer deletedCount, String deletedNumbers) {
    if (deletedCount == null) {
      return "";
    }
    if (deletedCount == 0) {
      return "No matching deliveries were deleted.";
    }
    String suffix = "";
    if (deletedNumbers != null && !deletedNumbers.isBlank()) {
      ParseResult parsed = parseDeliveryNumbers(deletedNumbers);
      if (!parsed.getNumbers().isEmpty()) {
        suffix =
            " ("
                + parsed.getNumbers().stream()
                    .map(num -> "#" + num)
                    .collect(Collectors.joining(", "))
                + ")";
      }
    }
    return "Permanently deleted "
        + deletedCount
        + (deletedCount == 1 ? " delivery" : " deliveries")
        + suffix
        + ".";
  }

  private static String encode(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
  }

  @Value
  static class ParseResult {
    List<Long> numbers;
    String errorMessage;
  }

  @Value
  static class DeliveryPreviewRow {
    long deliveryNumber;
    String status;
    String deliveryDate;
    String fromSite;
    String toSite;
    int itemCount;
    String itemsSummary;

    static DeliveryPreviewRow from(Delivery delivery) {
      String items =
          delivery.getItemList().isEmpty()
              ? "None"
              : String.join(", ", delivery.getItemList());
      return new DeliveryPreviewRow(
          delivery.getDeliveryNumber(),
          Optional.ofNullable(delivery.getDeliveryStatus()).orElse("—"),
          Optional.ofNullable(delivery.getDeliveryDate())
              .filter(s -> !s.isBlank())
              .orElse("—"),
          Optional.ofNullable(delivery.getFromSite()).filter(s -> !s.isBlank()).orElse("—"),
          Optional.ofNullable(delivery.getToSite()).filter(s -> !s.isBlank()).orElse("—"),
          delivery.getItemList().size(),
          items);
    }
  }
}
