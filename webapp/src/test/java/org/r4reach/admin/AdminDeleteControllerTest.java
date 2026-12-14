package org.r4reach.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.r4reach.TestConfiguration.jdbiTest;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.r4reach.TestConfiguration;
import org.r4reach.auth.LoginDao;
import org.r4reach.auth.UserRole;
import org.r4reach.auth.setup.password.SetupPasswordHelper;
import org.r4reach.auth.user.UserRoleService;
import org.r4reach.data.ItemStatus;
import org.r4reach.data.SiteType;
import org.r4reach.delivery.DeliveryDao;
import org.r4reach.delivery.DeliveryStatus;
import org.r4reach.dispatch.DispatchDao;
import org.r4reach.manage.ManageSiteDao;
import org.r4reach.util.PhoneNumberUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.ModelAndView;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminDeleteControllerTest {

  private static final String ADMIN_PHONE = "5558880001";
  private static final List<UserRole> DATA_ADMIN = List.of(UserRole.DATA_ADMIN);
  private static final List<UserRole> NOT_DATA_ADMIN = List.of(UserRole.USER_ADMIN);

  @Autowired private MockMvc mockMvc;

  private AdminDeleteController controller;
  private Cookie authCookie;

  @BeforeEach
  void setup() {
    SetupPasswordHelper.setup();
    TestConfiguration.setupDatabase();
    SetupPasswordHelper.withRegisteredNumber(ADMIN_PHONE);
    UserRoleService.grantRole(jdbiTest, ADMIN_PHONE, UserRole.DATA_ADMIN);
    authCookie = new Cookie("auth", LoginDao.generateAuthToken(jdbiTest, ADMIN_PHONE));
    controller = new AdminDeleteController(jdbiTest);
  }

  @Test
  void parsersHandleValidDuplicatesAndInvalidInput() {
    var phones = AdminDeleteController.parsePhoneNumbers("555-111-2222, 15551112222, 5553334444");
    assertThat(phones.getErrorMessage()).isNull();
    assertThat(phones.getValues()).containsExactly("15551112222", "15553334444");

    var badPhone = AdminDeleteController.parsePhoneNumbers("555-111-2222, 123");
    assertThat(badPhone.getErrorMessage()).contains("123");

    var ids = AdminDeleteController.parseNumericIds("#12, 15, 12 , ", "site ID");
    assertThat(ids.getErrorMessage()).isNull();
    assertThat(ids.getValues()).containsExactly(12L, 15L);

    var badId = AdminDeleteController.parseNumericIds("12, abc", "site ID");
    assertThat(badId.getErrorMessage()).contains("abc");
  }

  @Test
  void allDeleteEndpointsGateOnDataAdmin() {
    assertThat(
            controller
                .deleteUsersPage(NOT_DATA_ADMIN, ADMIN_PHONE, null, null, null)
                .getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteUsers(NOT_DATA_ADMIN, ADMIN_PHONE, "15551112222").getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteDriversPage(NOT_DATA_ADMIN, null, null, null).getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteDrivers(NOT_DATA_ADMIN, "15551112222").getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteSitesPage(NOT_DATA_ADMIN, null, null, null).getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteSites(NOT_DATA_ADMIN, "1").getViewName()).isEqualTo("redirect:/");
  }

  @Test
  void adminLandingShowsAllDeleteButtonsToDataAdmin() throws Exception {
    mockMvc
        .perform(get("/admin").header("host", "localhost").cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("/admin/deliveries")))
        .andExpect(content().string(containsString("/admin/delete-users")))
        .andExpect(content().string(containsString("/admin/delete-sites")))
        .andExpect(content().string(containsString("/admin/delete-drivers")));
  }

  @Test
  void deleteUsers_blocksSelfAndDeletesTargetWithDependencies() throws Exception {
    String targetPhone = "555-222-3333";
    String canonicalTarget = PhoneNumberUtil.toCanonical(targetPhone);
    DispatchDao.createDriver(jdbiTest, targetPhone, "Target Driver");

    // Cannot delete self while logged in.
    mockMvc
        .perform(
            get("/admin/delete-users")
                .param("query", ADMIN_PHONE)
                .header("host", "localhost")
                .cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("cannot delete your own")));

    // Lookup preview renders cleanly.
    mockMvc
        .perform(
            get("/admin/delete-users")
                .param("query", targetPhone + ", 555-999-0000")
                .header("host", "localhost")
                .cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Target Driver")))
        .andExpect(content().string(containsString("No user found for: 15559990000")));

    ModelAndView deleted = controller.deleteUsers(DATA_ADMIN, ADMIN_PHONE, canonicalTarget);
    assertThat(deleted.getViewName()).startsWith("redirect:/admin/delete-users?deletedCount=1");
    assertThat(DispatchDao.fetchDriversByPhones(jdbiTest, List.of(canonicalTarget))).isEmpty();
  }

  @Test
  void deleteDrivers_removesDriverProfileAndRoleButKeepsUserLogin() throws Exception {
    String driverPhone = "555-333-4444";
    String canonical = PhoneNumberUtil.toCanonical(driverPhone);
    DispatchDao.createDriver(jdbiTest, driverPhone, "Keep User");
    UserRoleService.grantRole(jdbiTest, driverPhone, UserRole.DISPATCHER);

    mockMvc
        .perform(
            get("/admin/delete-drivers")
                .param("query", driverPhone)
                .header("host", "localhost")
                .cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Keep User")));

    ModelAndView deleted = controller.deleteDrivers(DATA_ADMIN, canonical);
    assertThat(deleted.getViewName()).startsWith("redirect:/admin/delete-drivers?deletedCount=1");
    assertThat(DispatchDao.fetchDriversByPhones(jdbiTest, List.of(canonical))).isEmpty();
    // Underlying wss_user and non-driver role remain intact.
    assertThat(UserRoleService.fetchRolesForPhone(jdbiTest, driverPhone))
        .containsExactly(UserRole.DISPATCHER);
  }

  @Test
  void deleteSites_blocksWhenReferencedByDeliveryThenDeletesWhenUnblocked() throws Exception {
    long siteId = TestConfiguration.getSiteId(TestConfiguration.addSite(SiteType.SUPPLY_HUB));
    TestConfiguration.addItemToSite(siteId, ItemStatus.AVAILABLE, "water", -971);
    long otherSiteId =
        TestConfiguration.getSiteId(TestConfiguration.addSite(SiteType.DISTRIBUTION_CENTER));

    String deliveryKey =
        DeliveryDao.createDelivery(
            jdbiTest,
            DeliveryDao.CreateDeliveryRequest.builder()
                .fromSiteId(siteId)
                .toSiteId(otherSiteId)
                .deliveryStatus(DeliveryStatus.CREATING_DISPATCH)
                .items(List.of("Water"))
                .build());
    long deliveryNumber =
        DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, deliveryKey).orElseThrow().getDeliveryNumber();

    // Blocked while active delivery references the site, displaying comma-separated numbers.
    mockMvc
        .perform(
            get("/admin/delete-sites")
                .param("query", Long.toString(siteId))
                .header("host", "localhost")
                .cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Delete Deliveries: " + deliveryNumber)))
        .andExpect(content().string(containsString("Cannot delete while active deliveries")));

    ModelAndView blockedAttempt = controller.deleteSites(DATA_ADMIN, Long.toString(siteId));
    assertThat(blockedAttempt.getViewName())
        .isEqualTo("redirect:/admin/delete-sites?query=" + siteId);
    assertThat(ManageSiteDao.fetchSitesForDeletion(jdbiTest, List.of(siteId))).hasSize(1);

    // Once all referencing deliveries are completed/cancelled, deleting the site succeeds and
    // preserves the finished delivery's site name text.
    DeliveryDao.updateDeliveryStatus(jdbiTest, deliveryKey, DeliveryStatus.DELIVERY_COMPLETED);
    ModelAndView deleted = controller.deleteSites(DATA_ADMIN, Long.toString(siteId));
    assertThat(deleted.getViewName()).startsWith("redirect:/admin/delete-sites?deletedCount=1");
    assertThat(ManageSiteDao.fetchSitesForDeletion(jdbiTest, List.of(siteId))).isEmpty();
    var completedDelivery =
        DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, deliveryKey).orElseThrow();
    assertThat(completedDelivery.getFromSiteId()).isNull();
    assertThat(completedDelivery.getFromSite()).isNotBlank();
  }
}
