package forge.ai.simulation;

import java.util.ArrayList;
import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import com.google.gson.JsonObject;

import forge.ai.ComputerUtil;
import forge.ai.simulation.ForcedWinModel.AbilKind;
import forge.ai.simulation.ForcedWinPlanner.Line;
import forge.ai.simulation.ForcedWinPlanner.Step;
import forge.bench.rl.SolverDriver;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * solver-activation-limits-1210. Defect (live game 843c94f1, 2026-11-21, and 15 games on jar 88ff48bc, 2026-12-01): the
 * forced-win solver played Wall of Roots ("Activate only once each turn") up to five times in one turn. Each of its plays
 * was a fresh copy of the card's ability ({@code SpellAbility.copy}: a new id, no original ability), and the engine counts
 * activations per ability ({@code ActivationTable}), so every copy had none and passed its limit. The fix ties each copy
 * to the card's own ability ({@link ForcedWinProbe#countedCopy}), as the engine's own fresh instances are tied.
 * <ul>
 * <li>{@link #followerDropsSecondActivation}: a line adopted before the check, whose next step is a second Wall of Roots
 * activation, is dropped (no opinion: the seat decides) and the Wall stays at one activation. Fails on the baseline.</li>
 * <li>{@link #searchNoWinWithoutForest} / {@link #searchWinWithForest}: the solver's own search on the Wall of Roots
 * position (Grizzly Bears, two Giant Growth, the opponent at 8 with no blockers): no proven win without a land (legal
 * play makes 5 damage); a proven win with one Forest; no line uses the Wall twice. The first fails on the baseline if
 * the baseline's search finds the illegal line (as the live game did).</li>
 * <li>{@link #countedCopyKeepsGameLimit}: GameActivationLimit (Haunted Screen, "Activate only once") through the stack
 * path of a non-mana ability.</li>
 * </ul>
 */
public class SolverActivationLimitTest extends SimulationTest {

    /** The plan search's solver config as live (PlanSearch.Spec.solverConfig with the live string's solverCfg keys). */
    private static final String LIVE_SOLVER_CFG = "budgetMs=6000,cycles=true,engineMs=4000,evalReserveMs=1500,"
            + "hideOwnLibrary=true,breakOnCounter=true,engineAfterPlanFail=true,engineLongLoops=true,engineLoopBisect=true,"
            + "engineLoopHoist=true,engineLoopReach=true,engineMoves=true,engineNodesPerSearch=true,engineOpen=true,"
            + "engineRerun=true,engineTriggerTargets=true,engineVerify=true,followPay=true,historyLki=true,"
            + "landEntersProbe=true,loopMarginal=true,paySearch=true,planDiscardWall=true,planOrder=7,probeSettle=true,"
            + "readerPerGame=true,sourceColorsLive=true,sourceLeaves=true,sourceOutput=true,stackHistory=true,"
            + "tutorCast=true,unknownWorlds=true,verifyReplan=true,passBlockers=true,planLoops=true,engineModeChoice=true,"
            + "copyDungeon=true,costTax=true,drawGrowth=true,fetchThin=true,grantSacMana=true,payKeepUse=true,"
            + "pileTutorCast=true,protectUntilNext=true,lineOwnTarget=true,engineLoopLethalFirst=true,"
            + "engineLoopCloseFirst=true,protectLine=3";

    private Game game;
    private Player me, opp;
    private Card wall, bears;

    private static JsonObject cfg(final String spec) {
        final JsonObject o = new JsonObject();
        o.addProperty("budgetMs", "3000");
        o.addProperty("engineMs", "1500");
        o.addProperty("evalReserveMs", "1000");
        o.addProperty("wallGraceMs", "1000");
        o.addProperty("defense", "false");
        for (String kv : spec.split(",")) {
            final int eq = kv.indexOf('=');
            o.addProperty(kv.substring(0, eq), kv.substring(eq + 1));
        }
        o.addProperty("act", "false");
        return o;
    }

    /** Our main phase 1: Wall of Roots and Grizzly Bears (not sick), two Giant Growth; the opponent at 8, no blockers. */
    private void position(final boolean forest) {
        game = initAndCreateGame();
        me = game.getPlayers().get(1);
        opp = game.getPlayers().get(0);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        wall = addCard("Wall of Roots", me);
        bears = addCard("Grizzly Bears", me);
        wall.setSickness(false);
        bears.setSickness(false);
        if (forest) {
            addCard("Forest", me);
        }
        addCardToZone("Giant Growth", me, ZoneType.Hand);
        addCardToZone("Giant Growth", me, ZoneType.Hand);
        me.addLandPlayedThisTurn(); // no land drop left (none in hand either)
        opp.setLife(8, null);
        fillLibrary(me, 20);
        fillLibrary(opp, 20);
        game.getAction().checkStateEffects(true);
    }

    private SpellAbility wallMana() {
        for (SpellAbility m : wall.getManaAbilities()) {
            return m;
        }
        throw new AssertionError("Wall of Roots has no mana ability");
    }

    private int wallCounters() {
        return wall.getCounters(CounterEnumType.M0M1);
    }

    /**
     * The most times a line uses the Wall in one turn: its steps, REPEAT bodies times their count, and recorded payment
     * floats, counted afresh after each PASS (the count resets at cleanup, so a two-turn line may use it once per turn).
     */
    private int wallUses(final Line l) {
        int n = 0, most = 0;
        for (Step s : l.steps) {
            if (s.pass) {
                n = 0;
                continue;
            }
            n += uses(s, 1);
            most = Math.max(most, n);
        }
        return most;
    }

    private int uses(final Step s, final int mult) {
        int n = 0;
        if (s.kind == AbilKind.REPEAT && s.body != null) {
            for (Step b : s.body) {
                n += uses(b, mult * Math.max(1, s.times));
            }
            return n;
        }
        if (!s.pass && s.hostId == wall.getId()) {
            n += mult;
        }
        if (s.payFloats != null) {
            for (Step f : s.payFloats) {
                n += uses(f, mult);
            }
        }
        return n;
    }

    @Test
    public void followerDropsSecondActivation() {
        position(false);
        final String desc = wallMana().getDescription();
        final List<Step> steps = new ArrayList<>();
        steps.add(Step.floatMana(wall.getId(), wall.getName(), desc, 4)); // G
        steps.add(Step.floatMana(wall.getId(), wall.getName(), desc, 4)); // G again: illegal this turn
        final Line l = new Line(steps, List.of(), 0, 0, 0, 0, List.of(), "test");
        final SolverDriver driver = new SolverDriver(me, SolverDriver.config(cfg("breakOnCounter=true")));
        final ForcedWinSolver solver = driver.solver();
        solver.knownTopCount(game);
        solver.adopt(l);

        final ForcedWinSolver.Decision d1 = solver.decide(game);
        AssertJUnit.assertNotNull("the line's first Wall activation is played", d1.action);
        AssertJUnit.assertEquals(wall.getId(), d1.action.getHostCard().getId());
        AssertJUnit.assertTrue("played as the live seat plays it", ComputerUtil.handlePlayingSpellAbility(me, d1.action, null));
        AssertJUnit.assertEquals("one activation made", 1, wallCounters());
        AssertJUnit.assertEquals("counted on the card's own ability", 1, wallMana().getActivationsThisTurn());

        final ForcedWinSolver.Decision d2 = solver.decide(game);
        AssertJUnit.assertTrue("no second Wall of Roots activation this turn",
                d2.action == null || d2.action.getHostCard() == null || d2.action.getHostCard().getId() != wall.getId());
        AssertJUnit.assertFalse("the broken line is dropped: no opinion, the seat decides", d2.owned);
        AssertJUnit.assertFalse("the seat's own menu has no legal second activation either", wallMana().canPlay());
        AssertJUnit.assertEquals("still one activation", 1, wallCounters());
    }

    private List<ForcedWinSolver.Proposal> search(final boolean forest) {
        position(forest);
        final SolverDriver driver = new SolverDriver(me, SolverDriver.config(cfg(LIVE_SOLVER_CFG)));
        final ForcedWinSolver solver = driver.solver();
        solver.knownTopCount(game);
        final List<ForcedWinSolver.Proposal> out = new ArrayList<>();
        for (ForcedWinSolver.Proposal p : solver.propose(game)) {
            if (!p.setup) {
                out.add(p);
            }
        }
        for (ForcedWinSolver.Proposal p : out) {
            AssertJUnit.assertTrue("a proposed line uses Wall of Roots at most once: " + p.text,
                    wallUses((Line) p.line) <= 1);
        }
        AssertJUnit.assertEquals("the search does not activate the real Wall", 0, wallCounters());
        return out;
    }

    @Test
    public void searchNoWinWithoutForest() {
        final List<ForcedWinSolver.Proposal> ps = search(false);
        for (ForcedWinSolver.Proposal p : ps) {
            // a two-turn line (5 now, the Wall again next turn) is legal; only a win this turn needs the second {G}
            AssertJUnit.assertFalse("no proven win this turn: one {G} pumps the Bears to 5 of 8 (" + p.text + ")",
                    p.proven(1) && p.winTurn == 0);
        }
    }

    @Test
    public void searchWinWithForest() {
        final List<ForcedWinSolver.Proposal> ps = search(true);
        boolean won = false;
        for (ForcedWinSolver.Proposal p : ps) {
            won |= p.proven(1) && p.winTurn == 0;
        }
        AssertJUnit.assertTrue("with a Forest the legal win (two Giant Growth, 8 damage) is found", won);
    }

    /**
     * Wall of Roots' ability is a mana ability (no stack: MagicStack.add's mana branch records it). On the real game: after
     * one activation through the fixed path the printed ability's count is 1 and a second copy is refused, while a plain
     * copy (the old path) is still accepted; the count resets at cleanup (Game.onCleanupPhase), so it is legal again on
     * the next turn.
     */
    @Test
    public void manaAbilityCountsAndResetsNextTurn() {
        position(false);
        final SpellAbility first = ForcedWinProbe.countedCopy(wallMana(), me);
        first.setActivatingPlayer(me);
        AssertJUnit.assertTrue("the first activation is legal", first.canPlay());
        AssertJUnit.assertTrue(ComputerUtil.handlePlayingSpellAbility(me, first, null));
        AssertJUnit.assertEquals("one -0/-1 counter", 1, wallCounters());
        AssertJUnit.assertEquals("counted on the printed ability", 1, wallMana().getActivationsThisTurn());
        final SpellAbility second = ForcedWinProbe.countedCopy(wallMana(), me);
        second.setActivatingPlayer(me);
        AssertJUnit.assertFalse("a second counted copy is refused this turn", second.canPlay());
        wallMana().setActivatingPlayer(me);
        AssertJUnit.assertFalse("the printed ability is refused this turn", wallMana().canPlay());
        final SpellAbility plain = wallMana().copy(me);
        plain.setActivatingPlayer(me);
        AssertJUnit.assertTrue("the old path, a plain copy, still passes its limit (the defect)", plain.canPlay());
        final int turn = game.getPhaseHandler().getTurn();
        playUntilNextTurn(game);
        AssertJUnit.assertTrue("a new turn", game.getPhaseHandler().getTurn() > turn);
        AssertJUnit.assertEquals("the count resets at cleanup", 0, wallMana().getActivationsThisTurn());
        if (!wall.isInPlay()) {
            return; // the opponent's turn killed it: nothing more to check
        }
        final SpellAbility next = ForcedWinProbe.countedCopy(wallMana(), me);
        next.setActivatingPlayer(me);
        AssertJUnit.assertTrue("legal again on the next turn", next.canPlay());
    }

    @Test
    public void countedCopyKeepsGameLimit() {
        game = initAndCreateGame();
        me = game.getPlayers().get(1);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        final Card screen = addCard("Haunted Screen", me);
        for (int i = 0; i < 14; i++) {
            addCard("Wastes", me);
        }
        game.getAction().checkStateEffects(true);
        SpellAbility printed = null;
        for (SpellAbility sa : screen.getSpellAbilities()) {
            if (!sa.isManaAbility() && sa.getPayCosts() != null && sa.getPayCosts().getTotalMana().getCMC() == 7) {
                printed = sa;
            }
        }
        AssertJUnit.assertNotNull("Haunted Screen's once-only ability", printed);
        final SpellAbility first = ForcedWinProbe.countedCopy(printed, me);
        first.setActivatingPlayer(me);
        AssertJUnit.assertTrue("the first activation is legal", first.canPlay());
        AssertJUnit.assertTrue(ComputerUtil.handlePlayingSpellAbility(me, first, null));
        playUntilStackClear(game);
        AssertJUnit.assertEquals("counted on the card's own ability", 1, printed.getActivationsThisGame());
        final SpellAbility second = ForcedWinProbe.countedCopy(printed, me);
        second.setActivatingPlayer(me);
        AssertJUnit.assertFalse("a second copy is refused: Activate only once", second.canPlay());
    }
}
