package org.r4reach.admin.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.r4reach.TestConfiguration.jdbiTest;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.r4reach.TestConfiguration;
import org.r4reach.auth.LoginDao;
import org.r4reach.auth.UserRole;
import org.r4reach.auth.setup.password.SetupPasswordHelper;
import org.r4reach.auth.user.UserRoleService;
import org.r4reach.delivery.ConfirmationDao;
import org.r4reach.delivery.Delivery;
import org.r4reach.delivery.DeliveryDao;
import org.r4reach.delivery.DeliveryStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.ModelAndView;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminDeliveryControllerTest {

  private static final String ADMIN_PHONE = "5557770001";
  private static final List<UserRole> DATA_ADMIN = List.of(UserRole.DATA_ADMIN);
  private static final List<UserRole> NOT_DATA_ADMIN = List.of(UserRole.DISPATCHER);

  @Autowired private MockMvc mockMvc;

  private AdminDeliveryController controller;
  private Cookie authCookie;

  @BeforeEach
  void setup() {
    SetupPasswordHelper.setup();
    TestConfiguration.setupDatabase();
    SetupPasswordHelper.withRegisteredNumber(ADMIN_PHONE);
    UserRoleService.grantRole(jdbiTest, ADMIN_PHONE, UserRole.DATA_ADMIN);
    authCookie = new Cookie("auth", LoginDao.generateAuthToken(jdbiTest, ADMIN_PHONE));
    controller = new AdminDeliveryController(jdbiTest);
  }

  @Test
  void parseDeliveryNumbers_handlesCommasHashesDuplicatesAndInvalid() {
    var ok = AdminDeliveryController.parseDeliveryNumbers(" #1042, 1045, 1042 , ");
    assertThat(ok.getErrorMessage()).isNull();
    assertThat(ok.getNumbers()).containsExactly(1042L, 1045L);

    var blank = AdminDeliveryController.parseDeliveryNumbers("   ");
    assertThat(blank.getErrorMessage()).isNotNull();
    assertThat(blank.getNumbers()).isEmpty();

    var invalid = AdminDeliveryController.parseDeliveryNumbers("1042, abc");
    assertThat(invalid.getErrorMessage()).contains("abc");
    assertThat(invalid.getNumbers()).isEmpty();
  }

  @Test
  void pagesGateOnDataAdmin() {
    assertThat(
            controller.deleteDeliveriesPage(NOT_DATA_ADMIN, null, null, null).getViewName())
        .isEqualTo("redirect:/");
    assertThat(controller.deleteDeliveries(NOT_DATA_ADMIN, "-1").getViewName())
        .isEqualTo("redirect:/");
  }

  @Test
  void lookupAndDeleteRemovesDeliveriesItemsAndConfirmations() throws Exception {
    long siteId =
        jdbiTest.withHandle(
            h ->
                h.createQuery("select id from site where name = 'site2'")
                    .mapTo(Long.class)
                    .one());
    String key1 =
        DeliveryDao.createDelivery(
            jdbiTest,
            DeliveryDao.CreateDeliveryRequest.builder()
                .fromSiteId(siteId)
                .toSiteId(siteId)
                .deliveryStatus(DeliveryStatus.CREATING_DISPATCH)
                .items(List.of("Water"))
                .build());
    String key2 =
        DeliveryDao.createDelivery(
            jdbiTest,
            DeliveryDao.CreateDeliveryRequest.builder()
                .fromSiteId(siteId)
                .toSiteId(siteId)
                .deliveryStatus(DeliveryStatus.CONFIRMING)
                .items(List.of("Blankets"))
                .build());
    ConfirmationDao.dispatcherConfirm(jdbiTest, key2);
    long num1 =
        DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, key1).orElseThrow().getDeliveryNumber();
    long num2 =
        DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, key2).orElseThrow().getDeliveryNumber();

    long id1 =
        jdbiTest.withHandle(
            h ->
                h.createQuery("select id from delivery where wss_id = :num")
                    .bind("num", num1)
                    .mapTo(Long.class)
                    .one());
    long id2 =
        jdbiTest.withHandle(
            h ->
                h.createQuery("select id from delivery where wss_id = :num")
                    .bind("num", num2)
                    .mapTo(Long.class)
                    .one());

    // Render check through MockMvc (verifies strict Mustache compilation + lookup preview).
    mockMvc
        .perform(
            get("/admin/deliveries")
                .param("numbers", "#" + num1 + ", " + num2 + ", 999999")
                .header("host", "localhost")
                .cookie(authCookie))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("#" + num1)))
        .andExpect(content().string(containsString("#" + num2)))
        .andExpect(content().string(containsString("No delivery found for: #999999")));

    ModelAndView deleteView = controller.deleteDeliveries(DATA_ADMIN, num1 + "," + num2);
    assertThat(deleteView.getViewName()).startsWith("redirect:/admin/deliveries?deletedCount=2");

    assertThat(DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, key1)).isEmpty();
    assertThat(DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, key2)).isEmpty();
    // Existing seeded delivery BETA (-1) remains untouched.
    Optional<Delivery> beta = DeliveryDao.fetchDeliveryByPublicKey(jdbiTest, "BETA");
    assertThat(beta).isPresent();
    assertThat(
            jdbiTest.withHandle(
                h ->
                    h.createQuery(
                            "select count(*) from delivery_confirmation where delivery_id in (<ids>)")
                        .bindList("ids", List.of(id1, id2))
                        .mapTo(Integer.class)
                        .one()))
        .isZero();
    assertThat(
            jdbiTest.withHandle(
                h ->
                    h.createQuery(
                            "select count(*) from delivery_item where delivery_id in (<ids>)")
                        .bindList("ids", List.of(id1, id2))
                        .mapTo(Integer.class)
                        .one()))
        .isZero();
  }
}
