package com.life.life_backend;

import com.life.life_backend.economy.LocalBudget;
import com.life.life_backend.engine.LifeState;
import com.life.life_backend.engine.adult.AdultState;
import com.life.life_backend.engine.adult.ContactState;
import com.life.life_backend.engine.local.LocalSimulation;
import com.life.life_backend.engine.local.MortalityModel;
import com.life.life_backend.statistics.StatisticsImporter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "LIFE_TEST_DB_URL", matches = ".+")
@SpringBootTest(properties = {"spring.datasource.url=${LIFE_TEST_DB_URL}",
        "spring.datasource.username=${LIFE_TEST_DB_USERNAME:life_test}", "spring.datasource.password=${LIFE_TEST_DB_PASSWORD:}"})
@AutoConfigureMockMvc
class RelationshipInteractionIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean MortalityModel mortality;

    @BeforeAll
    static void prepare(@Autowired StatisticsImporter importer) throws Exception {
        importer.importBundled();
    }

    @Test
    void giftAffectsOnlyTheSelectedPersonAndIsChargedOnce() throws Exception {
        var game = game(360, 100_000, null);
        assertThat(actionIds(options(game, "mother"))).containsExactly("spend-time", "gift");
        assertThat(actionIds(options(game, "friend"))).containsExactly("reconcile");
        assertThat(actionIds(options(game, "brother"))).containsExactly("talk");
        assertThat(options(game, "late").path("available").asBoolean()).isFalse();
        assertThat(read(game, "").path("version").asLong()).isEqualTo(1);
        mvc.perform(get(game.interactions("mother")).cookie(guest())).andExpect(status().isNotFound());
        mvc.perform(get(game.interactions("unknown")).cookie(game.owner())).andExpect(status().isNotFound());

        assertThat(act(game, "friend", key(), 1, "gift", 409).path("code").asString()).isEqualTo("INTERACTION_UNAVAILABLE");
        var requestKey = key();
        var saved = act(game, "mother", requestKey, 1, "gift", 200);
        assertThat(saved.path("version").asLong()).isEqualTo(2);
        assertThat(saved.path("simulation").path("elapsedMonths").asInt()).isEqualTo(360);
        assertThat(person(saved, "mother").path("closeness").asInt()).isEqualTo(100);
        assertThat(person(saved, "mother").path("trust").asInt()).isEqualTo(100);
        assertThat(person(saved, "friend").path("closeness").asInt()).isEqualTo(45);
        assertThat(person(saved, "friend").path("trust").asInt()).isEqualTo(20);
        assertThat(saved.path("state").path("history").get(0).path("consequences").path("closeness").path("mother").asInt())
                .isEqualTo(2);
        assertThat(act(game, "mother", requestKey, 1, "gift", 200)).isEqualTo(saved);
        assertThat(act(game, "friend", requestKey, 1, "gift", 409).path("code").asString()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(act(game, "mother", key(), 1, "spend-time", 409).path("code").asString()).isEqualTo("VERSION_CONFLICT");
        assertThat(act(game, "mother", key(), 2, "spend-time", 409).path("code").asString()).isEqualTo("INTERACTION_UNAVAILABLE");
        assertThat(options(game, "mother").path("available").asBoolean()).isFalse();
        assertThat(actionIds(options(game, "friend"))).containsExactly("reconcile");
        var finances = read(game, "/finances");
        assertThat(finances.path("summary").path("availableBalance").decimalValue()).isEqualByComparingTo("400.00");
        assertThat(finances.path("ledger").size()).isEqualTo(1);
        var entry = finances.path("ledger").get(0);
        assertThat(entry.path("sourceId").asString()).isEqualTo("RELATIONSHIP_GIFT");
        assertThat(entry.path("relatedId").asString()).isEqualTo("mother");
        assertThat(entry.path("categoryId").asString()).isEqualTo("LEISURE_GIFTS");
    }

    @Test
    void childhoodSupportsFreeInteractionsAndHonorsStoryAndLifeState() throws Exception {
        var game = game(36, 0, null);
        assertThat(actionIds(options(game, "mother"))).containsExactly("spend-time");
        var result = act(game, "mother", key(), 1, "spend-time", 200);
        assertThat(person(result, "mother").path("closeness").asInt()).isEqualTo(100);
        assertThat(result.path("simulation").path("adult").isNull()).isTrue();
        jdbc.update("update life_session set state=jsonb_set(state,'{pendingDecision}',?::jsonb) where id=?",
                "{\"id\":\"test\",\"title\":\"Выбор\",\"options\":[]}", game.id());
        assertThat(actionIds(options(game, "friend"))).isEmpty();
        act(game, "friend", key(), 2, "reconcile", 409);
        jdbc.update("update life_session set state=jsonb_set(state,'{status}', '\"COMPLETE\"'::jsonb) where id=?", game.id());
        assertThat(actionIds(options(game, "friend"))).isEmpty();
        act(game, "friend", key(), 2, "reconcile", 409);
        assertThat(options(game, "friend").path("version").asLong()).isEqualTo(2);
        assertThat(actionIds(options(game(24, 0, null), "mother"))).isEmpty();
    }

    @Test
    void rareContactAndBrokenContactUseDifferentPaths() throws Exception {
        var contacts = Map.of("mother", contact(ContactState.Status.NO_CONTACT), "friend", contact(ContactState.Status.RARE_CONTACT),
                "brother", contact(ContactState.Status.RARE_CONTACT));
        var game = game(360, 100_000, adult(contacts));
        var options = options(game, "mother");
        assertThat(actionIds(options)).containsExactly("reach-out");
        assertThat(options.path("options").get(0).path("deferred").asBoolean()).isTrue();
        act(game, "mother", key(), 1, "gift", 409);
        assertThat(actionIds(options(game, "brother"))).containsExactly("check-in");
        var renewed = act(game, "brother", key(), 1, "check-in", 200);
        assertThat(person(renewed, "brother").path("contact").path("status").asString()).isEqualTo("IN_TOUCH");

        var sent = act(game, "mother", key(), 2, "reach-out", 200);
        assertThat(person(sent, "mother").path("contact").path("status").asString()).isEqualTo("NO_CONTACT");
        assertThat(person(sent, "mother").path("closeness").asInt()).isEqualTo(98);
        assertThat(options(game, "mother").path("reason").asString()).contains("уже началась");
        var progressed = body(mvc.perform(post(game.path() + "/step").cookie(game.owner()).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":3}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(progressed.path("state").path("history").get(2).path("title").asString()).isEqualTo("Ответ на сообщение");
        assertThat(person(progressed, "mother").path("contact").path("status").asString()).isIn("IN_TOUCH", "NO_CONTACT");
    }

    @Test
    void makingPeaceReducesRealPartnerConflictAndMatchesThePreview() throws Exception {
        var game = game(360, 0, adult(Map.of()));
        var options = options(game, "friend");
        assertThat(actionIds(options)).containsExactly("reconcile");
        var effects = options.path("options").get(0).path("effects");
        assertThat(effects.path("partnerConflict").asInt()).isEqualTo(-12);
        var saved = act(game, "friend", key(), 1, "reconcile", 200);
        assertThat(person(saved, "friend").path("trust").asInt()).isEqualTo(25);
        assertThat(saved.path("simulation").path("adult").path("partnership").path("conflict").asInt()).isEqualTo(48);
    }

    private Game game(int month, long balance, AdultState adult) throws Exception {
        var owner = guest();
        var born = body(mvc.perform(post("/api/v1/sessions/generated/local").cookie(owner).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content("{\"countryIso3\":\"RUS\"}"))
                .andExpect(status().isCreated()).andReturn());
        var id = UUID.fromString(born.path("id").asString());
        var relatives = List.of(new LocalSimulation.Person("mother", "mother", "Анна", -300, true, 98, 99),
                new LocalSimulation.Person("brother", "brother", "Дима", -48, true, 22, 65),
                new LocalSimulation.Person("friend", "friend", "Катя", 0, true, 45, 20),
                new LocalSimulation.Person("late", "father", "Иван", -360, false, 50, 50, "MALE", null, 24));
        var sim = new LocalSimulation(47, LocalSimulation.VERSION, LocalSimulation.STATISTICS,
                new LocalSimulation.BirthRequest("RUS", 2026), month, relatives, Map.of(), Set.of(), Map.of(), List.of(), null);
        var state = new LifeState(month / 12, LifeState.Status.ACTIVE, new LifeState.Stats(80, 70, 60, 65, 50, 0), null, List.of());
        var budget = new LocalBudget(month, balance, List.of(), List.of());
        jdbc.update("update life_session set simulation=?::jsonb,state=?::jsonb,local_budget=?::jsonb,adult_state=?::jsonb,life_highlights=null where id=?",
                json.writeValueAsString(sim), json.writeValueAsString(state), json.writeValueAsString(budget),
                adult == null ? null : json.writeValueAsString(adult), id);
        return new Game(owner, id);
    }

    private AdultState adult(Map<String, ContactState> contacts) {
        return new AdultState(AdultState.VERSION, 216, 0, new AdultState.Traits(50, 50, 50, 50),
                new AdultState.Education("SECONDARY", null, null, null, "COMPLETED"),
                new AdultState.Career("UNEMPLOYED", null, null, null, null, 0, 216, 0, 0, 50, 50, 0, 0, List.of()),
                new AdultState.Partnership("friend", "DATING", 350, false, 40, 60, List.of()),
                Map.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, "FAMILY_HOME", Set.of(), contacts);
    }

    private ContactState contact(ContactState.Status status) {
        return new ContactState(status, 216, 330, 360, ContactState.Reason.TIME_APART);
    }

    private Cookie guest() throws Exception {
        return MockCookie.parse(mvc.perform(post("/api/v1/guest").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNoContent()).andReturn().getResponse().getHeader("Set-Cookie"));
    }

    private JsonNode options(Game game, String person) throws Exception {
        return body(mvc.perform(get(game.interactions(person)).cookie(game.owner())).andExpect(status().isOk()).andReturn());
    }

    private JsonNode read(Game game, String suffix) throws Exception {
        return body(mvc.perform(get(game.path() + suffix).cookie(game.owner())).andExpect(status().isOk()).andReturn());
    }

    private JsonNode act(Game game, String person, String key, long version, String action, int statusCode) throws Exception {
        return body(mvc.perform(post(game.interactions(person)).cookie(game.owner()).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("expectedVersion", version, "actionId", action))))
                .andExpect(status().is(statusCode)).andReturn());
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private static JsonNode person(JsonNode session, String personId) {
        for (var person : session.path("simulation").path("family"))
            if (person.path("id").asString().equals(personId)) return person;
        throw new AssertionError("Missing person " + personId);
    }

    private static List<String> actionIds(JsonNode options) {
        var ids = new ArrayList<String>();
        options.path("options").forEach(option -> ids.add(option.path("id").asString()));
        return ids;
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private record Game(Cookie owner, UUID id) {
        String path() { return "/api/v1/sessions/" + id; }
        String interactions(String person) { return path() + "/relationships/" + person + "/interactions"; }
    }
}
