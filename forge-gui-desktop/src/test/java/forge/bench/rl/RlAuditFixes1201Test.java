package forge.bench.rl;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.ai.simulation.SimulationTest;
import forge.card.CardStateName;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import org.testng.annotations.Test;
import static org.testng.Assert.*;

/**
 * Regression tests for the 2026-12-01 RL bridge audit fixes:
 * (1) Adventure / MDFC back-face ability indices do not collide at 0;
 * (2) Full-library tutor delayedReveal does not flood RlKnowledge.known / Z_*_LIB_KNOWN;
 * (3) Unviewable face-down exiled cards retain their public LINK_EXILED_WITH relation;
 * (4) Mandatory attackers omit K_NONE when bestAttackViolations == 0.
 */
public class RlAuditFixes1201Test extends SimulationTest {

    @Test
    public void adventureAndMdfcAbilityIndicesAreDistinct() {
        final Game g = initAndCreateGame();
        final Player me = g.getPlayers().get(0);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);

        final Card giant = addCardToZone("Bonecrusher Giant", me, ZoneType.Hand);
        final SpellAbility creatureSpell = giant.getFirstSpellAbility();
        final SpellAbility adventureSpell = giant.getState(CardStateName.Secondary).getFirstSpellAbility();
        assertNotNull(creatureSpell, "front creature spell");
        assertNotNull(adventureSpell, "adventure spell");
        final int idxFront = RlCandidates.abilityIndex(giant, creatureSpell);
        final int idxAdv = RlCandidates.abilityIndex(giant, adventureSpell);
        assertEquals(idxFront, 0, "front face keeps index 0");
        assertTrue(idxAdv > 0, "adventure face must not collide at 0, got " + idxAdv);

        final Card valki = addCardToZone("Valki, God of Lies", me, ZoneType.Hand);
        final SpellAbility valkiSpell = valki.getFirstSpellAbility();
        final SpellAbility tibaltSpell = valki.getState(CardStateName.Backside).getFirstSpellAbility();
        assertNotNull(valkiSpell, "Valki front spell");
        assertNotNull(tibaltSpell, "Tibalt back spell");
        final int idxValki = RlCandidates.abilityIndex(valki, valkiSpell);
        final int idxTibalt = RlCandidates.abilityIndex(valki, tibaltSpell);
        assertEquals(idxValki, 0, "Valki keeps index 0");
        assertTrue(idxTibalt > 0, "Tibalt backside must not collide at 0, got " + idxTibalt);
    }

    @Test
    public void fullLibraryTutorRevealDoesNotFloodKnownLibrary() {
        final Game g = initAndCreateGame();
        final Player me = g.getPlayers().get(0);
        final Player opp = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        fillLibrary(me, 20);
        fillLibrary(opp, 20);
        final RlKnowledge k = new RlKnowledge(g);
        k.v2 = true;
        k.attach();

        final List<Card> allOppLib = new ArrayList<>(opp.getCardsIn(ZoneType.Library));
        k.onReveal(g, me, allOppLib, ZoneType.Library, opp);
        assertEquals(k.knownCount(k.seatOf(me)), 0,
                "full-library tutor reveal must not flood known library positions");
        assertFalse(k.opponentSeen(k.seatOf(me)).isEmpty(),
                "full-library opponent reveal still populates o_seen");

        final Card top = opp.getCardsIn(ZoneType.Library).get(0);
        k.onReveal(g, me, Collections.singletonList(top), ZoneType.Library, opp);
        assertTrue(k.knows(k.seatOf(me), top), "single-card top-of-library reveal still learns the card");
    }

    @Test
    public void faceDownExiledCardKeepsPublicExiledWithRelation() {
        final Game g = initAndCreateGame();
        final Player me = g.getPlayers().get(0);
        final Player opp = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        fillLibrary(me, 10);
        fillLibrary(opp, 10);

        final Card courier = addCard("Bomat Courier", opp);
        final Card exiled = addCardToZone("Lightning Bolt", opp, ZoneType.Exile);
        exiled.turnFaceDown(true);
        exiled.setExiledWith(courier);

        final CardIndex ci = CardIndex.of("Bomat Courier\t2\nLightning Bolt\t3\n".getBytes(StandardCharsets.UTF_8));
        final RlFeaturizer feat = new RlFeaturizer(ci);
        feat.setVersion(2);
        final RlFeaturizer.Obs obs = feat.observe(g, me, 0, true);
        final int courierTok = obs.pos(courier);
        final int exiledTok = obs.pos(exiled);
        assertTrue(courierTok >= 0, "courier token present");
        assertTrue(exiledTok >= 0, "face-down exiled token present");

        boolean found = false;
        for (int i = 0; i < obs.R; i++) {
            if (obs.relSrc[i] == exiledTok && obs.relDst[i] == courierTok
                    && obs.relType[i] == RlSchemaV2.R_LINKED
                    && obs.relArg[i] == RlSchemaV2.LINK_EXILED_WITH) {
                found = true;
                break;
            }
        }
        assertTrue(found, "unviewable face-down exiled card must emit public LINK_EXILED_WITH edge");
    }

    @Test
    public void mustAttackOmitsNoneCandidateWhenRequired() {
        final Game g = initAndCreateGame();
        final Player me = g.getPlayers().get(0);
        final Player opp = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, me);

        final Card forced = addCard("Goblin Guide", me);
        final Card optional = addCard("Grizzly Bears", me);
        final List<Card> possible = new ArrayList<>();
        possible.add(forced);
        possible.add(optional);
        final List<GameEntity> defenders = Collections.singletonList(opp);

        final JsonObject oppRef = new JsonObject();
        oppRef.addProperty("kind", "player");
        oppRef.addProperty("id", opp.getId());

        final JsonArray defs = new JsonArray();
        defs.add(oppRef);

        final JsonObject legalPairs = new JsonObject();
        legalPairs.add(String.valueOf(forced.getId()), defs);
        legalPairs.add(String.valueOf(optional.getId()), defs);

        final JsonObject mustAttack = new JsonObject();
        mustAttack.add(String.valueOf(forced.getId()), defs);

        final JsonObject body = new JsonObject();
        body.add("legalPairsTyped", legalPairs);
        body.add("mustAttackTyped", mustAttack);
        body.addProperty("bestAttackViolations", 0);

        final RlCandidates.Menu m = RlCandidates.build(g, me, "declareAttackers", "attackers", body,
                new Object[] {possible, defenders});
        assertNull(m.unposable, "attack menu posable");

        int forcedNone = 0;
        int forcedDef = 0;
        int optionalNone = 0;
        for (RlCandidates.Cand c : m.cands) {
            if (c.host == forced) {
                if (c.kind == RlSchema.K_NONE) {
                    forcedNone++;
                } else if (c.kind == RlSchema.K_DEFENDER) {
                    forcedDef++;
                }
            } else if (c.host == optional && c.kind == RlSchema.K_NONE) {
                optionalNone++;
            }
        }
        assertEquals(forcedNone, 0, "mandatory attacker must not be offered K_NONE");
        assertEquals(forcedDef, 1, "mandatory attacker keeps required defender");
        assertEquals(optionalNone, 1, "unconstrained attacker still has K_NONE");
    }
}
