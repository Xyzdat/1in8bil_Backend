package com.life.life_backend.engine.adult;

import com.life.life_backend.economy.LocalBudget;
import com.life.life_backend.engine.LifeState;
import com.life.life_backend.engine.local.LocalSimulation;
import com.life.life_backend.highlights.EventLink;
import com.life.life_backend.web.ApiFailure;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Evaluates only the actions that fit a particular person and the current checkpoint. */
public final class RelationshipInteractions {
    private static final long GIFT_COST = 60_000; // 600.00 game RUB
    private static final String RESTORE_CONTACT = "restore-contact";
    static final String PLAYER_INITIATED = "playerInitiatedInteraction";

    private RelationshipInteractions() { }

    public record Options(long version, String personId, boolean available, String reason, List<Option> options) { }
    public record Option(String id, String label, String description, BigDecimal cost, String currency,
                         boolean deferred, Effects effects) { }
    public record Effects(int closeness, int trust, int happiness, int relationships, int partnerSatisfaction, int partnerConflict) { }

    public static Options options(LifeState state, LocalSimulation sim, AdultState adult, LocalBudget budget,
                                  long version, String personId) {
        var person = sim.family().stream().filter(p -> p.id().equals(personId)).findFirst()
                .orElseThrow(() -> new ApiFailure(HttpStatus.NOT_FOUND, "RELATIVE_NOT_FOUND", "Близкий не найден."));
        if (state.status() == LifeState.Status.COMPLETE || state.stats().health() == 0)
            return unavailable(version, personId, "Жизнь персонажа завершена.");
        if (!person.alive()) return unavailable(version, personId, "Этот человек умер.");
        if (sim.month() < 36) return unavailable(version, personId, "Самостоятельные действия доступны с 3 лет.");
        if (state.pendingDecision() != null)
            return unavailable(version, personId, "Сначала ответьте на текущее сюжетное решение.");
        if (waitingForContact(adult, personId))
            return unavailable(version, personId, "Попытка возобновить связь уже началась. Продолжите жизнь, чтобы узнать результат.");
        if (sim.month() < sim.lastEvents().getOrDefault(cooldownKey(personId), 0))
            return unavailable(version, personId, "Дайте человеку время после последнего взаимодействия.");

        var relationship = adult == null ? null : adult.contacts().get(personId);
        var contact = relationship == null ? null : relationship.status();
        var partner = activePartner(adult == null ? null : adult.partnership(), personId);
        List<Action> actions;
        if (contact == ContactState.Status.NO_CONTACT) {
            actions = List.of(Action.REACH_OUT);
        } else if (person.trust() <= 30 || (partner != null && partner.conflict() >= 55)) {
            actions = List.of(Action.RECONCILE);
        } else if (contact == ContactState.Status.RARE_CONTACT) {
            actions = List.of(Action.CHECK_IN);
        } else if (person.closeness() <= 30) {
            actions = List.of(Action.TALK);
        } else if (person.closeness() >= 60 && person.trust() >= 55 && person.closeness() < 100
                && sim.month() >= 72 && budget.available() >= GIFT_COST) {
            actions = List.of(Action.SPEND_TIME, Action.GIFT);
        } else if (person.closeness() < 100 || person.trust() < 100) {
            actions = List.of(Action.SPEND_TIME);
        } else {
            return unavailable(version, personId, "Близость и доверие уже на максимуме.");
        }
        return new Options(version, personId, true, null,
                actions.stream().map(action -> action.option(state.stats(), person, partner, sim.month())).toList());
    }

    public static Options unavailable(long version, String personId, String reason) {
        return new Options(version, personId, false, reason, List.of());
    }

    static Option requireOption(Options options, String actionId) {
        if (!options.available()) throw unavailable(options.reason());
        return options.options().stream().filter(option -> option.id().equals(actionId)).findFirst()
                .orElseThrow(() -> unavailable("Это действие больше не подходит для текущих отношений или бюджета."));
    }

    static AdultLifeEngine.Transition apply(LifeState state, LocalSimulation sim, LocalBudget budget, AdultWorld world,
                                           AdultStoryCatalog catalog, UUID requestKey, String personId, Option option) {
        var action = Action.byId(option.id());
        var person = sim.family().stream().filter(p -> p.id().equals(personId)).findFirst().orElseThrow();
        String eventId = "relationship-" + requestKey;
        String sourceId = eventId;
        String template = "interaction:" + action.id;
        String text = action.eventText;
        if (action == Action.REACH_OUT) {
            var definition = catalog.get(RESTORE_CONTACT);
            sourceId = world.id("story");
            template = RESTORE_CONTACT;
            var story = new AdultState.Story(sourceId, template, "REVIEW", "ACTIVE", sim.month(),
                    sim.month() + definition.reviewMonths(), null, List.of(personId),
                    Map.of(PLAYER_INITIATED, "true"), List.of("ANSWER:write"));
            world.stories.add(story);
            text = new ContactSystem().act("reach_out", world, new StoryProgress(story)).text();
        } else if (world != null) {
            ContactSystem.interact(world, personId);
            improvePartnership(world, personId, option.effects());
        }

        if (action == Action.GIFT) {
            budget = budget.postTagged(eventId, "Подарок: " + person.name(), 0, GIFT_COST, false,
                    "RELATIONSHIP_GIFT", "LEISURE_GIFTS", personId);
        }
        var effects = option.effects();
        var family = new ArrayList<>(sim.family());
        int index = family.indexOf(person);
        family.set(index, new LocalSimulation.Person(person.id(), person.role(), person.name(), person.birthMonth(), person.alive(),
                person.closeness() + effects.closeness(), person.trust() + effects.trust(), person.sex(), person.occupation(),
                person.diedMonth(), person.death()));
        var cooldowns = new HashMap<>(sim.lastEvents());
        cooldowns.put(cooldownKey(personId), sim.month() + (action == Action.REACH_OUT ? 6 : 2));
        var updated = sim.evolve(sim.month(), family, sim.skills(), sim.flags(), cooldowns, sim.scheduled(), sim.pendingTemplate(), sim.death());

        var link = new EventLink(sourceId, template, "RELATIONSHIPS", "OUTCOME", sim.month(), null, action.id,
                option.label(), action.id, List.of(), List.of(personId), List.of());
        var history = new ArrayList<>(state.history());
        var closeness = effects.closeness() == 0 ? Map.<String, Integer>of() : Map.of(personId, effects.closeness());
        history.add(new LifeState.HistoryEvent(eventId, state.age(), option.label(), person.name() + " · " + text,
                new LifeState.Consequences(0, closeness), link));
        var s = state.stats();
        var stats = new LifeState.Stats(s.health(), s.happiness() + effects.happiness(), s.intelligence(),
                s.relationships() + effects.relationships(), s.appearance(), s.aura());
        return new AdultLifeEngine.Transition(new LifeState(state.age(), state.status(), stats, null, history),
                updated, world == null ? null : world.snapshot(), budget);
    }

    private static boolean waitingForContact(AdultState adult, String personId) {
        return adult != null && adult.stories().stream().anyMatch(story -> story.template().equals(RESTORE_CONTACT)
                && story.status().equals("ACTIVE") && story.stage().equals("REVIEW")
                && story.participants().contains(personId));
    }

    private static AdultState.Partnership activePartner(AdultState.Partnership partner, String personId) {
        if (partner == null || !personId.equals(partner.partnerId())) return null;
        return switch (partner.status()) {
            case "SEPARATED", "DIVORCED", "WIDOWED" -> null;
            default -> partner;
        };
    }

    private static void improvePartnership(AdultWorld world, String personId, Effects effects) {
        var partner = activePartner(world.partnership, personId);
        if (partner == null || (effects.partnerSatisfaction() == 0 && effects.partnerConflict() == 0)) return;
        world.partnership = new AdultState.Partnership(partner.partnerId(), partner.status(), partner.beganMonth(),
                partner.cohabiting(), partner.satisfaction() + effects.partnerSatisfaction(),
                partner.conflict() + effects.partnerConflict(), partner.milestones());
    }

    private static String cooldownKey(String personId) { return "#relationship-next:" + personId; }

    private static ApiFailure unavailable(String reason) {
        return new ApiFailure(HttpStatus.CONFLICT, "INTERACTION_UNAVAILABLE", reason);
    }

    private enum Action {
        SPEND_TIME("spend-time", "Провести время вместе", "Выберите занятие, которое понравится вам обоим.",
                "Вы нашли время для общего занятия и пообщались.", 4, 2, 2),
        GIFT("gift", "Подарить подарок", "Небольшой знак внимания.", "Небольшой подарок помог показать внимание.", 5, 1, 1),
        RECONCILE("reconcile", "Попробовать помириться", "Спокойно обсудите то, что задело, и выслушайте друг друга.",
                "Вы поговорили о том, что задело. Это помогло сделать первый шаг к примирению.", 3, 5, 0),
        TALK("talk", "Поговорить по душам", "Попробуйте понять, что вас отдалило.",
                "Вы поговорили и стали лучше понимать друг друга.", 3, 3, 0),
        CHECK_IN("check-in", "Возобновить общение", "Узнайте, как у близкого дела, и найдите время для разговора.",
                "Вы узнаёте, как у каждого дела, и снова находите время для общения.", 3, 2, 1),
        REACH_OUT("reach-out", "Написать и дождаться ответа", "Ответ может прийти на следующих шагах игры.",
                "", 0, 0, 0);

        private final String id;
        private final String label;
        private final String description;
        private final String eventText;
        private final int closeness;
        private final int trust;
        private final int happiness;

        Action(String id, String label, String description, String eventText, int closeness, int trust, int happiness) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.eventText = eventText;
            this.closeness = closeness;
            this.trust = trust;
            this.happiness = happiness;
        }

        static Action byId(String id) {
            for (var action : values()) if (action.id.equals(id)) return action;
            throw new IllegalArgumentException(id);
        }

        Option option(LifeState.Stats stats, LocalSimulation.Person person, AdultState.Partnership partner, int month) {
            int closenessGain = Math.min(closeness, 100 - person.closeness());
            int satisfaction = partner != null && (this == RECONCILE || this == SPEND_TIME)
                    ? Math.min(2, 100 - partner.satisfaction()) : 0;
            int conflict = partner != null && this == RECONCILE ? -Math.min(12, partner.conflict()) : 0;
            var effects = new Effects(closenessGain, Math.min(trust, 100 - person.trust()),
                    Math.min(happiness, 100 - stats.happiness()), Math.min(closenessGain / 3, 100 - stats.relationships()),
                    satisfaction, conflict);
            String title = this == SPEND_TIME && month - person.birthMonth() < 36 ? "Поиграть вместе" : label;
            return new Option(id, title, description, LocalBudget.money(this == GIFT ? GIFT_COST : 0), "RUB",
                    this == REACH_OUT, effects);
        }
    }
}
