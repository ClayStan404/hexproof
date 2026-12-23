// SPDX-License-Identifier: GPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Hexproof contributors

package org.hexproof.forge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import forge.game.GameStage;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbilityLayer;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.player.PlayerControllerHuman;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.hexproof.forge.NativeCallbackRegressionTest.card;
import static org.hexproof.forge.NativeCallbackRegressionTest.drive;
import static org.hexproof.forge.NativeCallbackRegressionTest.require;

/**
 * Zone-owner cast-from restrictions while a spell is on the stack.
 *
 * <p>Native priority examines every card in the game. For a spell that is
 * already on the stack, Forge's alternative-cost search examines a copy whose
 * cast-from zone is the stack itself, a shared zone without a player. A static
 * ability that filters spells by the zone their controller cast them from must
 * treat that copy as cast from neither a "your" nor a "their" zone instead of
 * dereferencing the missing player. An optional second argument runs only the
 * {@code doctor} or {@code proof} script.
 */
public final class NativeCastFromZoneRegressionTest {
    public static void main(String[] args) throws Exception {
        NativeProfile.create();
        try (NativeGuiBase base = new NativeGuiBase(args[0])) {
            GuiBase.setInterface(base.proxy());
            FModel.initialize(null, prefs -> {
                prefs.setPref(FPref.DECKGEN_CARDBASED, false);
                prefs.setPref(FPref.UI_SELECT_FROM_CARD_DISPLAYS, false);
                return null;
            });
            // Each script filters stack spells by their controller's cast-from zone:
            // the Doctor negates wasCastFromYourHand, the Proof requires it.
            boolean doctor = args.length < 2 || args[1].equals("doctor");
            boolean proof = args.length < 2 || args[1].equals("proof");
            require(doctor || proof, "Unknown cast-from scenario " + (args.length > 1 ? args[1] : ""));
            if (doctor) castFromZone(base, "The Twelfth Doctor", Keyword.DEMONSTRATE, false);
            if (proof) castFromZone(base, "Quandrix, the Proof", Keyword.CASCADE, true);
        }
        System.out.println("PASS native cast-from zone owner");
    }

    private static void castFromZone(NativeGuiBase base, String permanentName, Keyword granted,
                                     boolean grantedToHandSpell) throws Exception {
        JsonObject config = commander("native-cast-from-" + permanentName);
        try (NativeSession session = new NativeSession(config, base); var scope = session.context.enter()) {
            base.setTestSession(session);
            session.game.setAge(GameStage.Play);
            Player owner = session.game.getPlayers().get(0), opponent = session.game.getPlayers().get(1);
            session.game.setStartingPlayer(owner);
            session.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, owner, false, 15);
            Card permanent = card(session.game, owner, permanentName, ZoneType.Battlefield);
            permanent.setController(owner, session.game.getNextTimestamp());
            for (int i = 0; i < 3; i++) card(session.game, owner, "Mountain", ZoneType.Battlefield);
            Card spell = card(session.game, owner, "Pyretic Ritual", ZoneType.Hand);
            session.game.getAction().checkStaticAbilities();
            require(session.game.getAction().hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES),
                    permanentName + " does not affect the stack");
            var human = (PlayerControllerHuman) owner.getController();
            AtomicInteger priorities = new AtomicInteger(), payments = new AtomicInteger();
            drive(session, owner, () -> {
                SpellAbility cast = spell.getSpellAbilities().getFirst();
                require(PlaySpellAbility.playSpellAbility(human, owner, cast), permanentName + ": Pyretic Ritual was not cast");
                // A cast spell becomes a new object on the stack.
                Card stacked = onStack(session, spell.getId());
                require(stacked != null, permanentName + ": Pyretic Ritual did not reach the stack");
                // The phase loop recalculates static effects before granting priority again.
                session.game.getAction().checkStaticAbilities();
                require(stacked.hasKeyword(granted) == grantedToHandSpell,
                        permanentName + ": a spell cast from the hand " + (grantedToHandSpell ? "lost " : "gained ") + granted);

                // Native priority scans every card in the game, including this spell.
                // The first scan records the spell's activating player, so a restriction
                // behind wasCastByYou reaches the cast-from zone only in a later window.
                for (int window = 0; window < 2; window++) {
                    require(human.chooseSpellAbilityToPlay() == null, "Native priority ignored an explicit pass");
                    require(onStack(session, spell.getId()) != null, "Native priority consumed the spell on the stack");
                }
                // The real spell keeps the owner and type of the zone it was cast from.
                require(stacked.getCastFrom() == owner.getZone(ZoneType.Hand) && stacked.getCastSA() != null,
                        "The spell on the stack lost its cast-from zone");
                require(stacked.hasProperty("wasCastFromYourHand", owner, null, null)
                                && stacked.hasProperty("wasCastFromTheirHand", owner, null, null)
                                && stacked.hasProperty("wasCastFromYourHandByYou", owner, null, null),
                        "A spell cast from the owner's hand lost its cast-from zone");
                require(!stacked.hasProperty("wasCastFromYourHand", opponent, null, null)
                                && !stacked.hasProperty("wasCastFromYourGraveyard", owner, null, null),
                        "A spell cast from the owner's hand matched another owner or zone");

                // Forge's alternative-cost search gives a copy of a card that is already
                // on the stack this state: cast from the stack, which has no player.
                Card examined = CardCopyService.getLKICopy(stacked);
                examined.setLastKnownZone(session.game.getStackZone());
                examined.setCastFrom(session.game.getStackZone());
                examined.setCastSA(stacked.getCastSA());
                require(examined.getCastFrom().getPlayer() == null, "The stack zone unexpectedly has a player");
                for (String property : List.of("wasCastFromYourHand", "wasCastFromTheirHand", "wasCastFromYourHandByYou"))
                    require(!examined.hasProperty(property, owner, null, null),
                            property + " matched the shared stack zone");
                require(examined.hasProperty("!wasCastFromYourHand", owner, null, null),
                        "A spell cast from the shared stack zone was reported as cast from a hand");
            }, input -> {
                String type = input.get("type").getAsString();
                if (type.equals("payManaCost")) {
                    for (JsonElement element : input.getAsJsonArray("actions")) {
                        JsonObject action = element.getAsJsonObject();
                        String label = action.has("label") ? action.get("label").getAsString() : "";
                        if (action.get("id").getAsString().startsWith("card:") && label.startsWith("Mountain")) {
                            payments.incrementAndGet();
                            JsonObject act = NativeSession.object("type", "act");
                            act.addProperty("actionId", action.get("id").getAsString());
                            return act;
                        }
                    }
                    return NativeSession.object("type", "pay");
                }
                require(type.equals("chooseAction"), "Unexpected native input " + type);
                priorities.incrementAndGet();
                for (JsonElement element : input.getAsJsonArray("actions"))
                    require(!element.getAsJsonObject().has("cardId")
                                    || !element.getAsJsonObject().get("cardId").getAsString().equals(NativeSession.cardId(spell)),
                            "A spell on the stack was offered as a native action");
                return NativeSession.object("type", "pass");
            });
            require(priorities.get() == 2 && payments.get() >= 2,
                    permanentName + ": expected two priority windows after two Mountain payments, got "
                            + priorities.get() + " and " + payments.get());
        }
        System.out.println("PASS native cast-from zone " + permanentName);
    }

    private static Card onStack(NativeSession session, int id) {
        for (Card candidate : session.game.getStackZone().getCards(false))
            if (candidate.getId() == id) return candidate;
        return null;
    }

    private static JsonObject commander(String id) {
        JsonObject config = NativeIsolationRegressionTest.setup(id, 42);
        config.addProperty("variant", "commander"); config.addProperty("startingLife", 40);
        for (JsonElement entry : config.getAsJsonArray("players")) {
            JsonObject player = entry.getAsJsonObject();
            JsonArray deck = new JsonArray();
            for (int i = 0; i < 99; i++) deck.add(NativeSession.object("name", "Forest"));
            deck.add(NativeSession.object("name", "Karametra, God of Harvests")); player.add("deck", deck);
            JsonArray commanders = new JsonArray(); commanders.add("Karametra, God of Harvests");
            player.add("commanderNames", commanders);
        }
        return config;
    }
}
