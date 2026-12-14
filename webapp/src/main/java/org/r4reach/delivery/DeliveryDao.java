package org.r4reach.delivery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Query;
import org.jdbi.v3.core.statement.StatementContext;
import org.r4reach.data.ItemStatus;
import org.r4reach.data.SiteType;
import org.r4reach.incoming.webhook.NeedsMatchingController;
import org.r4reach.manage.inventory.InventoryDao;
import org.r4reach.util.PhoneNumberUtil;
import org.r4reach.util.PiiCrypto;
import org.r4reach.util.SecretCodeGenerator;

@Slf4j
public class DeliveryDao {

  public static void updateDeliveryStatus(
      Jdbi jdbi, String publicKey, DeliveryStatus deliveryStatus) {
    String previousStatus =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery(
                        "select delivery_status from delivery where public_url_key = :publicKey")
                    .bind("publicKey", publicKey)
                    .mapTo(String.class)
                    .findOne()
                    .orElse(null));
    String update =
        """
      update delivery
        set delivery_status = :deliveryStatus
      where public_url_key = :publicKey
      """;
    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(update)
                .bind("publicKey", publicKey)
                .bind("deliveryStatus", deliveryStatus.getAirtableName())
                .execute());
    if (deliveryStatus == DeliveryStatus.DELIVERY_COMPLETED
        && !DeliveryStatus.DELIVERY_COMPLETED.getAirtableName().equals(previousStatus)) {
      applyDropOffInventoryOnCompletion(jdbi, publicKey);
    }
  }

  /**
   * Updates the drop-off site's inventory when a delivery is completed: matching delivery items
   * listed as Needed or Urgently Needed become Available at non-pantry sites, while at Food
   * Pantries only Urgently Needed moves to Needed (keeping needs listed).
   */
  public static void applyDropOffInventoryOnCompletion(Jdbi jdbi, String publicKey) {
    record DropOffSite(long siteId, String siteTypeName) {}
    var dropOff =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery(
                        """
                        select d.to_site_id, st.name as site_type_name
                        from delivery d
                        join site s on s.id = d.to_site_id
                        left join site_type st on st.id = s.site_type_id
                        where d.public_url_key = :publicKey
                        """)
                    .bind("publicKey", publicKey)
                    .map(
                        (rs, ctx) ->
                            new DropOffSite(
                                rs.getLong("to_site_id"), rs.getString("site_type_name")))
                    .findOne()
                    .orElse(null));
    if (dropOff == null) {
      return;
    }

    boolean isFoodPantry = SiteType.FOOD_PANTRY.getText().equals(dropOff.siteTypeName());
    var sourceStatuses =
        isFoodPantry
            ? List.of(ItemStatus.URGENTLY_NEEDED.getText())
            : List.of(ItemStatus.URGENTLY_NEEDED.getText(), ItemStatus.NEEDED.getText());
    String targetStatus =
        isFoodPantry ? ItemStatus.NEEDED.getText() : ItemStatus.AVAILABLE.getText();

    var matchingItems =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery(
                        """
                        select distinct i.name
                        from site_item si
                        join item i on i.id = si.item_id
                        join item_status ist on ist.id = si.item_status_id
                        where si.site_id = :siteId
                          and ist.name in (<sourceStatuses>)
                          and (
                            i.id in (
                              select di.item_id
                              from delivery_item di
                              join delivery d on d.id = di.delivery_id
                              where d.public_url_key = :publicKey
                                and di.item_id is not null
                            )
                            or lower(i.name) in (
                              select lower(di.item_name)
                              from delivery_item di
                              join delivery d on d.id = di.delivery_id
                              where d.public_url_key = :publicKey
                                and di.item_name is not null
                            )
                          )
                        """)
                    .bind("siteId", dropOff.siteId())
                    .bindList("sourceStatuses", sourceStatuses)
                    .bind("publicKey", publicKey)
                    .mapTo(String.class)
                    .list());
    for (String itemName : matchingItems) {
      InventoryDao.updateItemStatus(jdbi, dropOff.siteId(), itemName, targetStatus);
    }
  }

  /** All deliveries, newest target date first — the data behind the dispatcher deliveries board. */
  public static List<Delivery> fetchAllDeliveries(Jdbi jdbi) {
    // fetchDeliveries always binds :id; "true" simply ignores it to select every row.
    return fetchDeliveries(jdbi, "true", Map.of());
  }

  /** A site the dispatcher can pick as a delivery's pickup or drop-off endpoint. */
  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class SiteOption {
    long id;
    String name;
    boolean selected;
  }

  public static List<SiteOption> fetchSiteOptions(Jdbi jdbi) {
    return fetchSiteOptions(jdbi, null);
  }

  /**
   * Site dropdown options. {@code selectedId} (nullable) marks the option to preselect — used by
   * the edit form to show a delivery's current pickup / drop-off site.
   */
  public static List<SiteOption> fetchSiteOptions(Jdbi jdbi, Long selectedId) {
    List<SiteOption> options =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery("select id, name from site order by lower(name)")
                    .mapToBean(SiteOption.class)
                    .list());
    if (selectedId != null) {
      options.forEach(option -> option.setSelected(option.getId() == selectedId));
    }
    return options;
  }

  /**
   * The inventory item names a pickup site has to give, as the picker's "available at this site"
   * suggestions. Uses {@link NeedsMatchingController#GIVEABLE_ITEM_FILTER}: a supply hub can give
   * items marked available or oversupply; any other site type (distribution center, food pantry)
   * can give its oversupply. Ordered by name.
   */
  public static List<String> fetchAvailableItemNamesForSite(Jdbi jdbi, long siteId) {
    String query =
        String.format(
            """
        select i.name
        from site_item si
        join site s on s.id = si.site_id
        join site_type st on st.id = s.site_type_id
        join item_status its on its.id = si.item_status_id
        join item i on i.id = si.item_id
        where s.id = :siteId
          and %s
        order by lower(i.name)
        """,
            NeedsMatchingController.GIVEABLE_ITEM_FILTER);
    return jdbi.withHandle(
        handle -> handle.createQuery(query).bind("siteId", siteId).mapTo(String.class).list());
  }

  /** Every inventory item name, ordered — the full catalog the picker's search can reach. */
  public static List<String> fetchAllItemNames(Jdbi jdbi) {
    return jdbi.withHandle(
        handle ->
            handle
                .createQuery("select name from item order by lower(name)")
                .mapTo(String.class)
                .list());
  }

  /** A dispatcher or driver a delivery can be assigned to, for a create-form dropdown. */
  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class PersonOption {
    long id;
    String name;
    boolean selected;
  }

  /**
   * Everyone holding the DISPATCHER role, as dropdown options. {@code selectedUserId} (nullable)
   * marks the option to preselect — typically the current user, who is always a dispatcher on the
   * create page.
   */
  public static List<PersonOption> fetchDispatcherOptions(Jdbi jdbi, Long selectedUserId) {
    return jdbi
        .withHandle(
            handle ->
                handle
                    .createQuery(
                        """
                    select distinct
                      u.id,
                      u.name_enc,
                      u.phone_enc,
                      coalesce(u.id = cast(:selectedUserId as bigint), false) selected
                    from wss_user u
                    join wss_user_roles wur on wur.wss_user_id = u.id
                    join wss_user_role role on role.id = wur.wss_user_role_id
                    where role.name = 'DISPATCHER' and u.removed = false
                    """)
                    .bind("selectedUserId", selectedUserId)
                    .map(DeliveryDao::toPersonOption)
                    .list())
        .stream()
        .sorted(
            Comparator.comparing(
                PersonOption::getName, Comparator.nullsLast(Comparator.naturalOrder())))
        .toList();
  }

  /**
   * Every driver (excluding blacklisted ones) as dropdown options, identified by their wss_user id.
   * {@code selectedUserId} (nullable) marks the option to preselect.
   */
  public static List<PersonOption> fetchDriverOptions(Jdbi jdbi, Long selectedUserId) {
    return jdbi
        .withHandle(
            handle ->
                handle
                    .createQuery(
                        """
                    select
                      u.id,
                      u.name_enc,
                      u.phone_enc,
                      coalesce(u.id = cast(:selectedUserId as bigint), false) selected
                    from driver d
                    join wss_user u on u.id = d.wss_user_id
                    where d.black_listed = false and u.removed = false
                    """)
                    .bind("selectedUserId", selectedUserId)
                    .map(DeliveryDao::toPersonOption)
                    .list())
        .stream()
        .sorted(
            Comparator.comparing(
                PersonOption::getName, Comparator.nullsLast(Comparator.naturalOrder())))
        .toList();
  }

  // The dropdown label mirrors the old SQL `coalesce(nullif(u.name,''), u.phone)`, but name and
  // phone are now encrypted, so decrypt both and pick the display value in Java.
  private static PersonOption toPersonOption(ResultSet rs, StatementContext ctx)
      throws SQLException {
    String name = PiiCrypto.decrypt(rs.getString("name_enc"));
    String display =
        name == null || name.isBlank() ? PiiCrypto.decrypt(rs.getString("phone_enc")) : name;
    return new PersonOption(rs.getLong("id"), display, rs.getBoolean("selected"));
  }

  /** The wss_user id for a phone number, used to preselect the current user in a dropdown. */
  public static Optional<Long> fetchUserIdByPhone(Jdbi jdbi, String phone) {
    if (phone == null || phone.isBlank()) {
      return Optional.empty();
    }
    return jdbi.withHandle(
        handle ->
            handle
                .createQuery(
                    "select id from wss_user where phone_hmac = :phoneHmac and removed = false")
                .bind("phoneHmac", PiiCrypto.blindIndex(PhoneNumberUtil.toCanonical(phone)))
                .mapTo(Long.class)
                .findOne());
  }

  /**
   * The dispatcher-entered fields for a brand-new delivery. The dispatcher and driver are chosen
   * from dropdowns, so they arrive as wss_user references; their name and phone are derived from
   * that record at read time rather than stored here.
   */
  @Value
  @Builder
  public static class CreateDeliveryRequest {
    Long fromSiteId;
    Long toSiteId;
    DeliveryStatus deliveryStatus;
    String targetDeliveryDate;
    Long dispatcherWssUserId;
    Long driverWssUserId;
    String dispatcherNotes;
    @Builder.Default List<String> items = List.of();
  }

  /**
   * Creates a delivery from dispatcher-entered fields, minting its own public url key and secret
   * codes (these were supplied by the Airtable feed before it was removed). Returns the new
   * delivery's public url key. {@code wss_id} is assigned by its column default sequence.
   */
  public static String createDelivery(Jdbi jdbi, CreateDeliveryRequest request) {
    String publicUrlKey = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    String insert =
        """
        insert into delivery(
          from_site_id, to_site_id, delivery_status, target_delivery_date,
          dispatcher_wss_user_id, driver_wss_user_id,
          dispatcher_notes, public_url_key, dispatch_code, driver_code)
        values(
          :fromSiteId, :toSiteId, :deliveryStatus,
          to_date(:targetDeliveryDate, 'YYYY-MM-DD'),
          :dispatcherWssUserId, :driverWssUserId,
          :dispatcherNotes, :publicUrlKey, :dispatchCode, :driverCode)
        """;
    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(insert)
                .bind("fromSiteId", request.getFromSiteId())
                .bind("toSiteId", request.getToSiteId())
                .bind("deliveryStatus", request.getDeliveryStatus().getAirtableName())
                .bind("targetDeliveryDate", blankToNull(request.getTargetDeliveryDate()))
                .bind("dispatcherWssUserId", request.getDispatcherWssUserId())
                .bind("driverWssUserId", request.getDriverWssUserId())
                .bind("dispatcherNotes", blankToNull(request.getDispatcherNotes()))
                .bind("publicUrlKey", publicUrlKey)
                .bind("dispatchCode", SecretCodeGenerator.generateCode())
                .bind("driverCode", SecretCodeGenerator.generateCode())
                .execute());

    addItemsToDelivery(jdbi, publicUrlKey, request.getItems());
    return publicUrlKey;
  }

  /** The dispatcher-editable fields of an existing delivery. Items are saved separately. */
  @Value
  @Builder
  public static class UpdateDeliveryRequest {
    Long fromSiteId;
    Long toSiteId;
    DeliveryStatus deliveryStatus;
    String targetDeliveryDate;
    Long dispatcherWssUserId;
    Long driverWssUserId;
    String dispatcherNotes;
  }

  /**
   * Applies dispatcher edits to a delivery's core fields (not its items — see {@link
   * #setDeliveryItems}).
   */
  public static void updateDelivery(Jdbi jdbi, String publicUrlKey, UpdateDeliveryRequest request) {
    String update =
        """
        update delivery set
          from_site_id = :fromSiteId,
          to_site_id = :toSiteId,
          delivery_status = :deliveryStatus,
          target_delivery_date = to_date(:targetDeliveryDate, 'YYYY-MM-DD'),
          dispatcher_wss_user_id = :dispatcherWssUserId,
          driver_wss_user_id = :driverWssUserId,
          dispatcher_notes = :dispatcherNotes
        where public_url_key = :publicUrlKey
        """;
    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(update)
                .bind("fromSiteId", request.getFromSiteId())
                .bind("toSiteId", request.getToSiteId())
                .bind("deliveryStatus", request.getDeliveryStatus().getAirtableName())
                .bind("targetDeliveryDate", blankToNull(request.getTargetDeliveryDate()))
                .bind("dispatcherWssUserId", request.getDispatcherWssUserId())
                .bind("driverWssUserId", request.getDriverWssUserId())
                .bind("dispatcherNotes", blankToNull(request.getDispatcherNotes()))
                .bind("publicUrlKey", publicUrlKey)
                .execute());
  }

  /**
   * Replaces a delivery's entire item list with the given names (dispatcher edit). Existing rows
   * are cleared and the submitted set re-inserted deduped; blank names are ignored. This is the
   * save path for the detail-page item picker, whose chip set is the authoritative list.
   */
  public static void setDeliveryItems(Jdbi jdbi, String publicUrlKey, List<String> itemNames) {
    jdbi.withHandle(
        handle ->
            handle
                .createUpdate(
                    "delete from delivery_item where delivery_id ="
                        + " (select id from delivery where public_url_key = :publicUrlKey)")
                .bind("publicUrlKey", publicUrlKey)
                .execute());
    addItemsToDelivery(jdbi, publicUrlKey, itemNames);
  }

  private static String blankToNull(String input) {
    return input == null || input.isBlank() ? null : input.strip();
  }

  /** The public-facing {@code wss_id} for a site's internal id, used to drive needs matching. */
  public static Optional<Long> fetchSiteWssId(Jdbi jdbi, long siteId) {
    return jdbi.withHandle(
        handle ->
            handle
                .createQuery("select wss_id from site where id = :id")
                .bind("id", siteId)
                .mapTo(Long.class)
                .findOne());
  }

  /**
   * Adds item names to a delivery as {@code delivery_item} rows, skipping any already on the
   * delivery (case-insensitive, across both item-referenced and free-text rows) and any duplicates
   * within the batch. Returns the number of rows actually inserted. Blank names are ignored.
   */
  public static int addItemsToDelivery(Jdbi jdbi, String publicUrlKey, List<String> itemNames) {
    if (itemNames == null || itemNames.isEmpty()) {
      return 0;
    }

    String existingNamesQuery =
        """
        select distinct name from (
          select i.name
          from delivery_item di
          join item i on i.id = di.item_id
          where di.delivery_id = (select id from delivery where public_url_key = :publicUrlKey)
          union
          select di.item_name name
          from delivery_item di
          where di.delivery_id = (select id from delivery where public_url_key = :publicUrlKey)
        ) A
        where name is not null
        """;
    List<String> existingNames =
        jdbi.withHandle(
            handle ->
                handle
                    .createQuery(existingNamesQuery)
                    .bind("publicUrlKey", publicUrlKey)
                    .mapTo(String.class)
                    .list());
    Set<String> seen = new HashSet<>();
    existingNames.stream().map(name -> name.toLowerCase(Locale.ROOT)).forEach(seen::add);

    String insertItem =
        """
        insert into delivery_item(delivery_id, item_name)
        values((select id from delivery where public_url_key = :publicUrlKey), :itemName)
        """;
    int added = 0;
    for (String itemName : itemNames) {
      if (itemName == null || itemName.isBlank()) {
        continue;
      }
      String stripped = itemName.strip();
      if (!seen.add(stripped.toLowerCase(Locale.ROOT))) {
        continue;
      }
      jdbi.withHandle(
          handle ->
              handle
                  .createUpdate(insertItem)
                  .bind("publicUrlKey", publicUrlKey)
                  .bind("itemName", stripped)
                  .execute());
      added++;
    }
    return added;
  }

  // Folds the encrypted wss_user identity columns into the display fields, reproducing the old SQL
  // coalesce(wss_user_col, legacy_delivery_col): the decrypted wss_user value if present, else the
  // legacy plaintext delivery.* fallback.
  private static DeliveryData decryptContacts(DeliveryData d) {
    d.setDispatcherName(preferDecrypted(d.getDispatcherNameEnc(), d.getDispatcherName()));
    d.setDispatcherNumber(preferDecrypted(d.getDispatcherNumberEnc(), d.getDispatcherNumber()));
    d.setDriverName(preferDecrypted(d.getDriverNameEnc(), d.getDriverName()));
    d.setDriverNumber(preferDecrypted(d.getDriverNumberEnc(), d.getDriverNumber()));
    d.setFromContactName(preferDecrypted(d.getFromContactNameEnc(), d.getFromContactName()));
    d.setFromContactPhone(preferDecrypted(d.getFromContactPhoneEnc(), d.getFromContactPhone()));
    d.setToContactName(preferDecrypted(d.getToContactNameEnc(), d.getToContactName()));
    d.setToContactPhone(preferDecrypted(d.getToContactPhoneEnc(), d.getToContactPhone()));
    return d;
  }

  private static String preferDecrypted(String enc, String legacy) {
    String decrypted = PiiCrypto.decrypt(enc);
    return decrypted != null ? decrypted : legacy;
  }

  // get
  @Data
  @AllArgsConstructor
  @NoArgsConstructor
  public static class DeliveryData {
    long deliveryId;
    String publicUrlKey;
    String deliveryStatus;
    Long dispatcherWssUserId;
    Long driverWssUserId;
    String dispatcherName;
    String dispatcherNumber;
    String dispatcherNotes;
    String driverName;
    String driverNumber;
    String licensePlateNumbers;
    String targetDeliveryDate;

    String fromSiteName;
    Long fromSiteId;
    private String fromAddress;
    private String fromCity;
    private String fromState;
    private String fromContactName;
    private String fromContactPhone;
    private String fromHours;

    String toSiteName;
    Long toSiteId;
    private String toAddress;
    private String toCity;
    private String toState;
    private String toContactName;
    private String toContactPhone;
    private String toHours;

    private String dispatchCode;
    private String driverStatus;

    /**
     * Driver code is used to update driverStatus. It is not used to do confirmations. The driver
     * confirm code is used for confirmations.
     */
    private String driverCode;

    private String cancelReason;

    // Encrypted wss_user identity for the dispatcher/driver/site-contacts. Fetched alongside the
    // legacy plaintext delivery.* fallbacks above; decryptContacts() folds them together (decrypted
    // wss_user value if present, else the legacy fallback) to reproduce the old SQL coalesce.
    private String dispatcherNameEnc;
    private String dispatcherNumberEnc;
    private String driverNameEnc;
    private String driverNumberEnc;
    private String fromContactNameEnc;
    private String fromContactPhoneEnc;
    private String toContactNameEnc;
    private String toContactPhoneEnc;
  }

  public static Optional<Delivery> fetchDeliveryByPublicKey(Jdbi jdbi, String publicUrlKey) {
    String whereClause = "d.public_url_key = :id";
    var results = fetchDeliveries(jdbi, whereClause, Map.of("id", publicUrlKey));
    if (results.isEmpty()) {
      return Optional.empty();
    } else {
      return Optional.of(results.getFirst());
    }
  }

  public static List<Delivery> fetchDeliveriesBySiteId(Jdbi jdbi, Long siteId) {
    String whereClause =
        """
    d.from_site_id = :id
    or d.to_site_id = :id
    """;
    return fetchDeliveries(jdbi, whereClause, Map.of("id", siteId));
  }

  public static List<Delivery> fetchDeliveriesByDriverPhoneNumber(Jdbi jdbi, String driverPhone) {
    // The driver phone is either the referenced wss_user's phone (new deliveries) or the legacy
    // driver_number, synced from Airtable and not stored canonically. The wss_user phone is now
    // encrypted, so match it via its blind index; fall back to canonicalizing the legacy
    // driver_number in SQL only when there is no linked user.
    String canonical = PhoneNumberUtil.toCanonical(driverPhone);
    String whereClause =
        """
              driverUser.phone_hmac = :driverPhoneHmac
              or (
                driverUser.phone_hmac is null
                and case
                      when length(regexp_replace(d.driver_number, '[^0-9]+', '', 'g')) = 10
                        then '1' || regexp_replace(d.driver_number, '[^0-9]+', '', 'g')
                      else regexp_replace(d.driver_number, '[^0-9]+', '', 'g')
                    end = :id
              )
            """;
    return fetchDeliveries(
        jdbi,
        whereClause,
        Map.of("id", canonical, "driverPhoneHmac", PiiCrypto.blindIndex(canonical)));
  }

  public static List<Delivery> fetchDeliveriesByNumbers(Jdbi jdbi, List<Long> deliveryNumbers) {
    if (deliveryNumbers == null || deliveryNumbers.isEmpty()) {
      return List.of();
    }
    return fetchDeliveries(
        jdbi,
        "d.wss_id in (<deliveryNumbers>)",
        query -> query.bindList("deliveryNumbers", deliveryNumbers));
  }

  /**
   * Permanently removes the deliveries matching {@code deliveryNumbers} (their {@code wss_id}
   * numbers) along with their items and confirmation rows inside one transaction. Returns the
   * number of {@code delivery} rows deleted.
   */
  public static int deleteDeliveriesByNumbers(Jdbi jdbi, List<Long> deliveryNumbers) {
    if (deliveryNumbers == null || deliveryNumbers.isEmpty()) {
      return 0;
    }
    return jdbi.inTransaction(
        handle -> {
          List<Long> deliveryIds =
              handle
                  .createQuery("select id from delivery where wss_id in (<deliveryNumbers>)")
                  .bindList("deliveryNumbers", deliveryNumbers)
                  .mapTo(Long.class)
                  .list();
          if (deliveryIds.isEmpty()) {
            return 0;
          }
          handle
              .createUpdate("delete from delivery_item where delivery_id in (<deliveryIds>)")
              .bindList("deliveryIds", deliveryIds)
              .execute();
          handle
              .createUpdate(
                  "delete from delivery_confirmation where delivery_id in (<deliveryIds>)")
              .bindList("deliveryIds", deliveryIds)
              .execute();
          return handle
              .createUpdate("delete from delivery where id in (<deliveryIds>)")
              .bindList("deliveryIds", deliveryIds)
              .execute();
        });
  }

  private static List<Delivery> fetchDeliveries(
      Jdbi jdbi, String whereClause, Map<String, Object> bindings) {
    return fetchDeliveries(jdbi, whereClause, query -> bindings.forEach(query::bind));
  }

  private static List<Delivery> fetchDeliveries(
      Jdbi jdbi, String whereClause, Consumer<Query> binder) {
    String select =
        String.format(
            """
    select
      d.wss_id deliveryId,
      d.public_url_key publicUrlKey,
      d.delivery_status deliveryStatus,
      d.target_delivery_date targetDeliveryDate,
      d.dispatcher_wss_user_id dispatcherWssUserId,
      d.driver_wss_user_id driverWssUserId,
      d.dispatcher_name dispatcherName,
      dispatcher.name_enc dispatcherNameEnc,
      d.dispatcher_number dispatcherNumber,
      dispatcher.phone_enc dispatcherNumberEnc,
      d.dispatcher_notes dispatcherNotes,
      d.driver_name driverName,
      driverUser.name_enc driverNameEnc,
      d.driver_number driverNumber,
      driverUser.phone_enc driverNumberEnc,
      d.driver_license_plates licensePlateNumbers,
      d.cancel_reason cancelReason,

      coalesce(fromSite.name, d.pickup_site_name) fromSiteName,
      fromSite.id fromSiteId,
      coalesce(fromSite.address, d.pickup_address) fromAddress,
      coalesce(fromSite.city, d.pickup_city) fromCity,
      coalesce(fromCounty.state, d.pickup_state) fromState,
      d.pickup_contact_name fromContactName,
      fromPc.name_enc fromContactNameEnc,
      d.pickup_contact_phone fromContactPhone,
      fromPc.phone_enc fromContactPhoneEnc,
      coalesce(fromSite.hours, d.pickup_hours) fromHours,

      coalesce(toSite.name, d.dropoff_site_name) toSiteName,
      toSite.id toSiteId,
      coalesce(toSite.address, d.dropoff_address) toAddress,
      coalesce(toSite.city, d.dropoff_city) toCity,
      coalesce(toCounty.state, d.dropoff_state) toState,
      d.dropoff_contact_name toContactName,
      toPc.name_enc toContactNameEnc,
      d.dropoff_contact_phone toContactPhone,
      toPc.phone_enc toContactPhoneEnc,
      coalesce(toSite.hours, d.dropoff_hours) toHours,

      d.dispatch_code,
      d.driver_status,
      d.driver_code driverCode
    from delivery d
    left join wss_user dispatcher on dispatcher.id = d.dispatcher_wss_user_id
    left join wss_user driverUser on driverUser.id = d.driver_wss_user_id
    left join site fromSite on fromSite.id = d.from_site_id
    left join county fromCounty on fromCounty.id = fromSite.county_id
    left join wss_user fromPc on fromPc.id = fromSite.primary_contact_wss_user_id
    left join site toSite on toSite.id = d.to_site_id
    left join county toCounty on toCounty.id = toSite.county_id
    left join wss_user toPc on toPc.id = toSite.primary_contact_wss_user_id
    where (%s)
    order by d.target_delivery_date desc
    """,
            whereClause);
    List<Delivery> deliveries =
        jdbi
            .withHandle(
                handle -> {
                  var query = handle.createQuery(select);
                  binder.accept(query);
                  return query.mapToBean(DeliveryData.class).list();
                })
            .stream()
            .map(DeliveryDao::decryptContacts)
            .map(Delivery::new)
            .toList();

    String selectDeliveryItems =
        """
      select distinct A.name
      from
      (
      select
        i.name
      from delivery_item di
      join item i on i.id = di.item_id
      where di.delivery_id = (select id from delivery where wss_id = :deliveryId)
      union
      select
        di.item_name name
      from delivery_item di
      where di.delivery_id = (select id from delivery where wss_id = :deliveryId)
      ) A
      order by A.name;
      """;

    String selectConfirmations =
        """
      select
         dc.confirm_type confirmRole,
         dc.delivery_accepted confirmed,
         dc.secret_code code
      from delivery_confirmation dc
      join delivery d on d.id = dc.delivery_id
      where d.public_url_key = :publicUrlKey
      """;

    for (Delivery delivery : deliveries) {
      List<String> items =
          jdbi.withHandle(
              handle ->
                  handle
                      .createQuery(selectDeliveryItems)
                      .bind("deliveryId", delivery.getDeliveryNumber())
                      .mapTo(String.class)
                      .list());
      delivery.addItems(items.stream().filter(Objects::nonNull).sorted().toList());

      List<DeliveryConfirmation> confirmations =
          jdbi.withHandle(
              handle ->
                  handle
                      .createQuery(selectConfirmations)
                      .bind("publicUrlKey", delivery.getPublicKey())
                      .mapToBean(DeliveryConfirmation.class)
                      .list());
      delivery.addConfirmations(confirmations);
    }

    return deliveries;
  }
}
