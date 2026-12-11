package forge.ai.simulation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import forge.ai.AiCache;
import forge.ai.AiPlayDecision;
import forge.ai.ComputerUtilCost;
import forge.ai.PlayerControllerAi;
import forge.ai.simulation.ForcedWinModel.AbilKind;
import forge.ai.simulation.ForcedWinPlanner.Line;
import forge.ai.simulation.ForcedWinPlanner.Step;
import forge.game.Game;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;

/**
 * Lane doomsday-solver-1012: the forced-win solver's engine search, for what the cheap width search cannot model
 * (abilities that target cards, costs that sacrifice or exile other cards, casting from the graveyard, combat). A
 * depth-first search on Forge game copies over OUR legal actions this turn: each node is a copy at our main-phase
 * priority with an empty stack; a move is one legal ability (its targets as Forge AI chooses them, or each of a few of
 * our own permanents) or "attack with everything"; the move is played in a fresh copy of the node with the opponent
 * acting through its visible board (its hidden hand removed) until our next main-phase priority with an empty stack.
 * A transposition set on {@link PlayoutKeys#stateKey} prunes repeated positions; the previous move's ability is tried
 * first (loops). Budgets: nodes, depth and wall time.
 *
 * <p>Copies of copies keep their own id counters (a clone of the parent's), so no copy ever touches the live game's
 * counters or reuses an id its own game already holds.</p>
 */
final class ForcedWinEngine {

    static final class Stats {
        int nodes, copies, moves;
        /** labeller-v2 (a): moves applied to rank choice variants (part of {@link #moves}). */
        int cacApplies;
        /** solver-gaps-1015: moves cut at the wall (a step still running at the search's deadline, or a refused attack). */
        int cut;
        /** solver-gaps-1015: our attack declarations the rules refused (handed to Forge AI). */
        int refusedAttacks;
        long nanos;
        /** search-bones-1015 (c): nodes pruned by the progress table, loops found, body repetitions applied. */
        int pruned, loops, loopReps, loopWins;
        /** unified-search-1106 (report only): moves that threw, and the last error. */
        int moveErrors;
        /** unified-search-1106 (report only): found wins another library world refuted. */
        int refutedWins;
        /** loop-exec-1107 (report only, printed when non-zero): hoisted fast-forwards tried and won, bisections run. */
        int hoists, hoistWins, bisects;
        String lastMoveError = "";
        /**
         * bvw-step1-build-1024 (read-only): move steps played (mainLoopStep calls inside moves), searches stopped by the
         * deadline, and by a node or step cap.
         */
        long steps;
        int deadlineStops, capStops;
        /**
         * coverage-fix-1102 (diagnostics only, never read to decide): one entry per cap stop: which counter stopped the
         * search and its value and limit there ({@code {reason, value, limit}}; reason nodes, steps, cards or aiWork).
         */
        final java.util.List<Object[]> capEvents = new java.util.ArrayList<>();
        /**
         * bvw-step1-build-1024 (review #10): searches whose pass stopped at the node cap with nodes spent by EARLIER
         * searches (the cap compares the solver's lifetime node count; known generator limit), counted apart from
         * {@link #capStops} (this search's own node, step or card cap).
         */
        int lifetimeStops;
        /**
         * bvw-step1-build-1024 (review #11, read-only): fast-forwards stopped because the path's copies plus the loop's
         * live copies would exceed pathCards (also counted in {@link #pathPrunes}), and the most cards the path and a
         * fast-forward's live copies held at once (by the copy-time card counts pathCards uses).
         */
        int loopCardStops;
        long peakLive;
        /** bvw-step1-build-1024 (read-only): cards in the game copies the searches made (a copy's cost, time and memory). */
        long cards;
        /** bvw-step1-build-1024 (read-only): branches not entered because the path's copies would exceed pathCards. */
        int pathPrunes;
        /** solver-cap12 round 3 (R3-3): nodes whose moves were value-ordered, and value passes that failed. */
        int ordered, orderFails;
        /**
         * sdcc-order-1111 (engineFocus; report only, printed when non-zero): the largest allowance of unproductive moves a
         * search reached, moves left out for the allowance, and moves the search found productive / not.
         */
        int focusDepth, focusSkips, focusGains, focusInert;
        /**
         * sdcc-multitarget-loop-1119 (loopLethalFirst; report only, printed when non-zero): attacks tried at a loop's lethal
         * count ({@link ForcedWinEngine#lethalAttack}), and those that won.
         */
        int lethalAttacks, lethalWins;
        /**
         * sdcc-loopclose-1119 (loopCloseFirst; report only, printed when non-zero): moves whose trigger variant aimed at the
         * move's own host was searched first, and moves where that variant was not led because the trigger's effect on its
         * target is harmful ({@link TriggerTargets#harmful}).
         */
        int closeFirst, closeGuarded;

        String summary() {
            return "engineNodes=" + nodes + " engineCopies=" + copies + " moves=" + moves + " engineMs=" + nanos / 1_000_000
                    + (refutedWins > 0 ? " refutedWins=" + refutedWins : "")
                    + (hoists > 0 || bisects > 0 ? " hoists=" + hoists + " hoistWins=" + hoistWins + " bisects=" + bisects : "")
                    + (moveErrors > 0 ? " moveErrors=" + moveErrors + " lastMoveError=" + lastMoveError : "")
                    + (cut > 0 ? " engineCut=" + cut : "") + (refusedAttacks > 0 ? " refusedAttacks=" + refusedAttacks : "")
                    + (loops > 0 || pruned > 0 ? " pruned=" + pruned + " loops=" + loops + " loopReps=" + loopReps
                            + " loopWins=" + loopWins : "")
                    + (ordered > 0 || orderFails > 0 ? " ordered=" + ordered + " orderFails=" + orderFails : "")
                    + (focusSkips > 0 || focusGains > 0 || focusInert > 0 ? " focusDepth=" + focusDepth + " focusSkips="
                            + focusSkips + " focusGains=" + focusGains + " focusInert=" + focusInert : "")
                    + (lethalAttacks > 0 ? " lethalAttacks=" + lethalAttacks + " lethalWins=" + lethalWins : "")
                    + (closeFirst > 0 || closeGuarded > 0 ? " closeFirst=" + closeFirst + " closeGuarded=" + closeGuarded : "");
        }
    }

    // ------------------------------------------------------------------ the wall (solver-gaps-1015)

    /**
     * A step of a game loop the solver drives ran past its wall, or the rules refused a seat's attack declaration twice
     * in one combat. Thrown from inside the rules engine's own loops (the seat's controller); the play-out that runs the
     * step catches it and drops the play-out. No stack trace: it is control flow.
     */
    static final class OutOfBudget extends RuntimeException {
        OutOfBudget(String why) {
            super(why, null, false, false);
        }
    }

    /** Throw {@link OutOfBudget} when {@code wall} (System.nanoTime(); 0 = none) has passed. */
    static void checkWall(long wall, String where) {
        if (wall != 0 && forge.game.WorkClock.nanoTime() > wall) {
            throw new OutOfBudget("wall: " + where);
        }
        if (forge.ai.AiWork.spent()) {
            // rollout-budget-1101: the decision's Forge AI work cap is spent (no budget open = never here)
            throw new OutOfBudget(forge.ai.AiWork.CAP + ": " + where);
        }
    }

    /**
     * One combat's attack declarations by a seat the solver drives. When the rules refuse a declaration (an attack
     * restriction such as "no more than one creature can attack", or a requirement such as "attacks Gideon if able"
     * broken by an attack at the player) they ask the same seat again with the same Combat, for ever if the answer does
     * not change: exploit-panel-1015's games hung 110 minutes in the engine's alpha strike. The first refusal clears the
     * declaration and hands it to Forge AI; a second ends the play-out.
     */
    static final class AttackGuard {
        private Combat last;
        private int refused;
        /** Declarations the rules refused, over all combats. */
        int total;

        /** 0 = this combat's first declaration; 1 = the rules refused it (the combat is cleared). Throws after that. */
        int next(Combat combat, long wall) {
            checkWall(wall, "attack declaration");
            if (combat == last) {
                refused++;
            } else {
                last = combat;
                refused = 0;
            }
            if (refused > 1) {
                throw new OutOfBudget("attack declaration refused " + refused + " times");
            }
            if (refused == 1) {
                combat.clearAttackers();
                total++;
            }
            return refused;
        }
    }

    /**
     * Forge AI as a seat in the solver's play-outs, bounded: its attack declarations go through an {@link AttackGuard},
     * and its declarations and priority answers check the wall. Subclasses script the first declaration of a combat.
     */
    static class GuardedAi extends LookaheadSearch.RolloutAi {
        /** The wall (System.nanoTime()); 0 = none. */
        long wall;
        private final AttackGuard attackGuard = new AttackGuard();
        /**
         * bvw-step1-build-1024 (0 = none, the default, and then nothing changes): budget=counter's deterministic stand-in
         * for the wall: this seat's priority answers and combat declarations in one play-out or engine move, at most.
         * Past it the play-out (or move) is cut as at the wall (an engine loop that keeps asking the seat, such as a
         * declaration the rules refuse for ever, ends here instead of running without bound).
         */
        long callLimit;
        private long calls;

        GuardedAi(Game g, Player p, forge.LobbyPlayer lp) {
            super(g, p, lp);
        }

        GuardedAi bounded(long wall) {
            this.wall = wall;
            return this;
        }

        /** bvw-step1-build-1024: cap this seat's calls (budget=counter; 0 = none). */
        GuardedAi callLimited(long limit) {
            this.callLimit = limit;
            return this;
        }

        private void checkCalls(String where) {
            if (callLimit > 0 && ++calls > callLimit) {
                throw new OutOfBudget("calls: " + where + " (" + callLimit + ")");
            }
        }

        /** Attack declarations of this seat the rules refused. */
        int refusedAttacks() {
            return attackGuard.total;
        }

        /** This combat's first attack declaration: Forge AI's, unless a subclass scripts it. */
        void declareFirst(Player attacker, Combat combat) {
            super.declareAttackers(attacker, combat);
        }

        @Override
        public final void declareAttackers(Player attacker, Combat combat) {
            checkCalls("attack declaration");
            if (attackGuard.next(combat, wall) == 0) {
                declareFirst(attacker, combat);
            } else {
                super.declareAttackers(attacker, combat);
            }
        }

        @Override
        public void declareBlockers(Player defender, Combat combat) {
            checkWall(wall, "block declaration");
            checkCalls("block declaration");
            super.declareBlockers(defender, combat);
        }

        @Override
        public List<SpellAbility> chooseSpellAbilityToPlay() {
            checkWall(wall, "priority");
            checkCalls("priority");
            return super.chooseSpellAbilityToPlay();
        }
    }

    static final class Limits {
        int nodes = 250;
        /**
         * sdcc-bridge-1111 (solverCfg planBridge; null = off, the default, and then nothing changes): the root's moves are
         * only those of these host cards (the opaque step a width-search setup line ends with), and the search's id scope
         * continues the one the root game was played in (the root is a copy the solver played a line's prefix in, not
         * the live game).
         */
        Set<Integer> rootHosts;
        Object rootIds;
        /** unified-search-1106 (false = off): node copies skip static effects naming cards a belief world swapped out. */
        boolean staleStatics = false;
        /**
         * unified-search-1106 (false = off): a loop body may be any length; a fast-forward stops at what the opponent's life,
         * library or poison needs at the body's measured rate, not at a fixed count; and it copies the game once per chunk,
         * chunks doubling, not once per step. More budget plays longer loops.
         */
        boolean longLoops = false;
        /** engine-reach-1107 (false = off): node copies keep this turn's may-play and activation counts ({@link GameCopier#setTurnLimits}). */
        boolean turnLimits = false;
        // M1 engine-reach-1107: moves
        /** engine-reach-1107 (false = off): a single-target ability is offered on each opponent first, not only on our permanents. */
        boolean oppTargets = false;
        /** engine-reach-1107 (false = off): the top card of our library is looked at for moves (a permission to play it). */
        boolean libraryTop = false;
        /**
         * engine-reach-1107 (false = off): a mana ability of a nonland permanent is a move, one per source class and colour. A
         * source can then be tapped before it leaves or untaps.
         */
        boolean floatMana = false;
        /**
         * engine-reach-1107 (false = off, with floatMana): a nonland source's float that keeps the source comes right after the
         * previous move's ability, before other moves; floats that sacrifice their source stay late.
         */
        boolean floatFirst = false;
        // M2 engine-reach-1107: loop reach
        /**
         * engine-reach-1107 (false = off, needs longLoops): at each doubling of a loop's fast-forward, a small search from the
         * position reached, leaving out the body's own moves. The line stops at the first count that wins, at that doubling, in
         * place of a fixed cap. No win by the last count leaves the loop as before.
         */
        boolean loopOutlets = false;
        /** engine-reach-1107: nodes of one such search. */
        int outletNodes = 6;
        /**
         * loop-exec-1107 (false = off, with loopOutlets): a loop that fast-forwards with no win is tried again from each
         * earlier node of its path, root first, in each rotation of its body whose first step that node can play. The
         * moves the path made before the loop (a payoff spent early) are then not yet made. The count stops at the first
         * doubling whose outlet search wins; no win leaves the search as before.
         */
        boolean loopHoist = false;
        /** loop-exec-1107: the most hoisted fast-forwards one search tries. */
        int hoistMax = 12;
        /**
         * loop-exec-1107 (false = off, with loopOutlets): when an outlet search first wins at a doubling, the counts between
         * the last losing doubling and it are bisected with the same outlet search; the line takes the smallest winning count.
         */
        boolean loopBisect = false;
        /**
         * sdcc-multitarget-loop-1119 (false = off, with loopOutlets and loopHoist): a loop fast-forward that stopped at a
         * count whose attackers are lethal past the opponent's untapped creatures ({@link #lethalPastBlockers}) tries the
         * attack alone there first ({@link ForcedWinEngine#lethalAttack}, two nodes, past the root pass move's share), before
         * the hoist, whose doubling outlet searches could spend the budget first; a hoisted fast-forward tries it once, at its
         * first lethal doubling. No win leaves the search exactly as with the key off.
         */
        boolean loopLethalFirst = false;
        /**
         * sdcc-loopclose-1119 (false = off): a move that tapped its own host and caused a targeting trigger of ours that can
         * target that host (among the trigger's first variants) has that variant searched first, ahead of the move with Forge
         * AI's own target, unless the trigger's effect on its target is harmful (line-own-target-1119's classification,
         * {@link TriggerTargets#harmful}). The variant set is unchanged (a reorder only). The unordered searches only
         * (dfs0 and engineFocus's); under engineOrder the children are ranked by value.
         */
        boolean loopCloseFirst = false;
        /**
         * engine-reach-1107 (false = off, with longLoops): a round back to an ancestor is also a loop when the boards match and
         * our hand holds at least the ancestor's cards (draws are kept, the library may shrink), with progress.
         */
        boolean looseCycles = false;
        /**
         * sdcc-loops-1111 (engineLoopCredit; false = off, nothing changes; needs cycles and longLoops): unbounded resource
         * loops. (1) A round back to an ancestor's position that only adds mana to our pool is a loop (the credit); a loop
         * that moves no kill counter is fast-forwarded to the count at which the pool covers what our cards could spend
         * (an X cost: twice the opponents' life), or our tokens their life and blockers, at most {@link #creditCap}, with
         * no outlet search at the doublings; then a sink search (first ply: X above zero) or, for tokens, the pass and
         * attack, before the hoists (a hoisted loop of this kind does the same); a loop that moves a kill counter is
         * fast-forwarded in an outlet search too. (2) An X cost is offered at the largest X our mana pays; zero X goes last. (3) A land just played is tapped for mana first when a sacrifice cost of ours could take it. (4)
         * Trigger answers: an optional trigger of ours that Forge AI declines is tried with "yes", and after a forced
         * trigger target the next targeting trigger's targets branch too (two chained targets). Loop bodies are located
         * by name (fungible copies).
         */
        boolean loopCredit = false;
        /** sdcc-loops-1111: the most repetitions of a credit loop one fast-forward plays. */
        int creditCap = 96;
        /** sdcc-loops-1111: nodes of the sink search after a mana loop. */
        int sinkNodes = 24;
        /** sdcc-loops-1111: the most second targets tried after one forced trigger target (our tapped engines first). */
        int chainVariants = 2;
        // M3 engine-reach-1107: frontier
        /**
         * engine-reach-1107 (0 = off): the share of the time, in percent, the depth-first search keeps; the rest goes to a frontier
         * search, each pick alternating between the best state delta and the oldest node.
         */
        int frontierAfterPct = 0;
        /** engine-reach-1107: the most nodes the frontier holds. */
        int frontierMax = 96;
        /**
         * unified-search-1106 (null = off): a found win must also win here (a play-out in another world of our library), or the
         * search goes on; and at each node the moves that drew from our library are searched after the others, so a line
         * that needs no luck is found first.
         */
        java.util.function.Predicate<List<Step>> verify;
        /** house p7/p12/p13/p15/p16/p17 (false = off): node copies get the matching GameCopier keys. */
        boolean stalePlayerStatics = false;
        boolean offBattlefieldLimits = false;
        boolean historyLki = false;
        boolean copyBackFace = false;
        boolean copyDungeon = false; // sdcc-copycast-1114
        boolean stackAbilityCopies = false;
        boolean stackHistory = false;
        /**
         * choice-search-1105 (CAP-2, live port of solver-cap12-1030 #149; false = off): pass 1's share of {@link #nodes}
         * counted from this search's start. Off, it compares the solver's lifetime node count, so a solver that lives the
         * whole game gets no same-turn engine nodes after its first searches.
         */
        boolean perSearchNodes;
        /**
         * kill-line-1106 (port of solver-gaps-1104, engineTriggerTargets; false = off): {@link TriggerTargets#wide}, at
         * most triggerVariants trigger targets per move.
         */
        boolean triggerTargets;
        int triggerVariants = 8;
        int depth = 64;
        int branching = 8;
        int targetVariants = 3;
        /**
         * labeller-v2 (a) (false = v1): every choice of our seat in a move's window (own-zone picks, scry, surveil,
         * discard, library order, shuffle) branches: up to cacVariants answers per choice (Forge AI's included), the
         * others ranked by the static value of the position after the move, from at most cacCap enumerated answers.
         */
        boolean cac;
        int cacVariants = 6, cacCap = 48;
        /** labeller-v2 (e) (false = v1): payment variants of a move: distinct untapped remainders, up to payVariants. */
        boolean pay;
        int payVariants = 3;
        int maxSteps = 1500;
        /** Also search lines that pass the turn once (win by our next turn). */
        boolean passTurn = true;
        /**
         * solver-gaps-1015: the hard wall (System.nanoTime()) no step of a move may run past; 0 = the search's deadline.
         * The deadline only stops new nodes, so a move begun before it may finish up to the wall (a Brain Freeze move
         * that wins just after the deadline is kept).
         */
        long wall;
        /**
         * search-bones-1015 (c), off by default: the transposition table keys a node by its state with the monotone
         * counters taken out ({@link #coarseKey}) and keeps their vector ({@link #progress}); a node that a seen one
         * dominates is pruned, and a move sequence that repeats with progress is fast-forwarded as one REPEAT move.
         */
        boolean cycles;
        /** (c): the most repetitions of a loop body one REPEAT move plays. */
        int repeatCap = 64;
        /**
         * solver-cap12-1030 round 2 (R2-3; false = off, byte-identical): the general loop abstraction, with {@link #cycles}.
         * A child whose {@link #macroKey} equals an ancestor's on this turn's path (up to {@link #loopWindow} moves back)
         * and whose counters dominate the ancestor's with a strict gain (progress, mana in pool or hand) is a loop; the
         * fast-forward keeps checkpoints at 1, 2, 4, ... repetitions and the last, the DFS continues from each (largest
         * first) with the body's own moves dropped (the outlet search), and a repetition is progress only while a gaining
         * counter is below its generic ceiling ({@link #ceilings}: the stop rule). The cap is {@link #loopCap}.
         */
        boolean loopMacro;
        /** Review #154 S2 (loopMacro3; false = off): the loop ceilings count a repeatable mana sink (D5). */
        boolean loopMacro3;
        /**
         * R2-4 (c), engineAnyWindow (false = off): a search rooted outside our main phase (the opponent's end step, say)
         * rests a move at our next priority with an empty stack in the root's turn and phase, not only at our main phase.
         */
        boolean anyWindow;
        /** endstep-rows-1103 (engineEveryWindow): a root at any window; we never attack outside our own turn. */
        boolean everyWindow;
        /**
         * endstep-rows-1103 (enginePassBudget; false = off): the pass that passes the turn gets the search's full step and
         * card budgets from its own start (as each pass gets its own nodes), not what the this-turn pass left.
         */
        boolean passBudget;
        /**
         * solver-gaps-1104 (enginePassFirst; false = off): in the pass that searches lines crossing the turn, the pass
         * moves are tried first at each node that has not passed yet. They were last, behind the branching cap's distinct moves, so on
         * a board with that many other moves the second pass never passed (a setup the turn before the kill was never
         * searched). Deterministic: only the order changes.
         */
        boolean passFirst;
        /**
         * solver-gaps-1104 (enginePassToEnd; false = off; read with anyWindow): from a node of our turn the second pass
         * also offers PASS_END, a pass that rests at our priority in the opponent's end step (empty stack) of the next
         * turn: the instant-speed window before our turn. The node there is not "passed": its moves are what is legal at
         * instant speed, then a PASS to our next main phase. A setup cast in that window is seen by the opponent only at
         * its end step.
         */
        boolean passToEnd;
        /**
         * solver-gaps-1104 (enginePassScale; 0 or 1 = off): the turn-crossing pass's node budget is this many times its
         * half of the search's nodes, and (with passBudget) its step and card budgets this many times the search's: a
         * line that crosses a turn gets budget for both turns (work units, N4).
         */
        int passScale;
        /**
         * solver-gaps-1104 (engineAltLines; 0 = off): the DFS (Forge's move order; not with an engine valuer) records up
         * to this many distinct winning lines before it returns, so a line that fails verification (an opponent who saw
         * the setup answers it) does not hide another (the same setup at their end step). Budget stops after the first
         * line are not caps (as off, which never searched past it).
         */
        int altLines;
        /** solver-gaps-1104 (engineTriggerTargets; false = off): {@link TriggerTargets#wide}, at most triggerVariants. */
        int loopWindow = 8;
        int loopCap = 128;
        /**
         * solver-cap12-1030 R3-3 (null = off, byte-identical): the engine's move order. At each node up to {@link #orderCap}
         * distinct moves (and their variants) are applied first, a win returns at once, and the rest are searched in the
         * order of one batched value pass of this valuer (Forge's order on ties or a failed pass); the branching cap then
         * applies in that order.
         */
        ChooseACard.Valuer order;
        int orderCap = 24;
        /** R3-4 (a) (false = off): X branches inside engine moves (up to {@link #xVariants} values, see xValues). */
        boolean xChoice;
        int xVariants = 8;
        /**
         * R3-5 (false = off): the root may be our priority with the opponent's items on the stack (a response): a move
         * also rests at our next priority in the root's turn and phase when the top of the stack is not ours.
         */
        boolean stack;
        /** R3-4 (b) (false = off): an engine move's cost cards branch (COST kind, through MoveAi's own CacHook). */
        boolean costChoice;
        /**
         * owner-misplays-1113 (false = off): the modes of a modal spell or ability of ours are a choice point of the
         * move (MODE kind): Forge AI's own set first, then every other legal set as a variant (all of them: a modal
         * card has few). Without it the search plays a modal spell only with the modes Forge AI would pick.
         */
        boolean modeChoice;
        /**
         * search-bones-1015: our library's known top in the root copy (pile memory); the rest is shuffled there. -1 (the
         * default) keeps the real order.
         */
        int ownKnownTop = -1;
        /** known-lib-1102: our library's pinned cards in the root copy (kept at their index with the known top; null none). */
        java.util.Set<Integer> ownPinned = null;
        /** sdcc-leak-1111: the root's unknown library cards are put in id order before the shuffle (false = as before). */
        boolean ownCanonical = false;
        /** honest-belief-1020: the solver's re-draw of the opponents' hidden cards at the root (null = off). */
        ForcedWinSolver.Redraw redraw;
        /**
         * bvw-step1-build-1024 (0 = none, the default, and then nothing changes): the move steps one search may play;
         * past it no new node starts (budget=counter's deterministic stand-in for the engine deadline).
         */
        int totalSteps;
        /** bvw-step1-build-1024 (0 = none): budget=counter's per-seat call cap in each move ({@link GuardedAi#callLimit}). */
        long callLimit;
        /**
         * bvw-step1-build-1024 (0 = none, the default): the cards one search's game copies may hold in all; past it no new
         * node starts. Copying dominates the engine's time and memory, so this is budget=counter's stand-in for the engine
         * deadline (a deep loop line on a large board grows the copies; steps alone do not see it).
         */
        long totalCards;
        /**
         * bvw-step1-build-1024 (0 = none, the default): budget=counter's memory guard: the cards the copies on the current
         * DFS path (every one alive) may hold; a deeper node is not entered (as at the depth limit).
         */
        long pathCards;
        /**
         * sdcc-order-1111 (engineFocus; false = off, and then nothing changes): the depth-first search is repeated with a
         * growing allowance for unproductive moves per line (0, 1, 2, ...), each repetition this turn first and then across
         * the turn, so the lines made only of moves that do something for us are searched before any other. A move is
         * productive when the position after it shows a gain the engine can read without knowing the card: the opponent
         * lost life, library, hand or a creature or gained poison; we gained life, a token or a permanent, untapped one,
         * have more mana to spend, raised the storm count without drawing, searched our library, took a card back into
         * our hand, moved an attached permanent to another bearer, or can play an ability we could not (see {@link #focusGain}). Anything else spends the line's
         * allowance: 1 for floating mana, 2 for any other move (a draw from the unknown library included). A move class
         * seen only unproductive in this search is not applied again where the allowance does not cover it, moves of
         * interchangeable cards are tried once, and classes on this solver's earlier winning lines are tried first
         * ({@link #focusKillers}). The branching cap counts the moves followed. Not with an engine valuer
         * ({@link #order}) or the frontier.
         */
        boolean focus;
        /** sdcc-order-1111 (with focus; null = this search only): move classes of this solver's earlier winning lines. */
        Set<String> focusKillers;
    }

    /** A search node: a game copy at our priority, with its own id scope. */
    static final class Node {
        Game g;
        Player me;
        Object ids;
        /** The node's game turn, and whether the path has passed the turn once (horizon: our next turn). */
        int turn;
        boolean passed;
        final List<Step> path = new ArrayList<>();
        /** search-bones-1015 (c): the node this one was reached from, and this node's progress vector. */
        Node parent;
        /** unified-search-1106: {@link #coarseKey}, cached before this node's game is given up. */
        private String coarse;

        String coarse() {
            if (coarse == null) {
                coarse = coarseKey(g, me);
            }
            return coarse;
        }
        long[] pv;
        /** bvw-step1-build-1024: the cards in this node's copy. */
        int cards;
        /** R2-3 (loopMacro): this node's {@link #macroKey}, and on a loop checkpoint node the body whose moves it drops. */
        String mk;
        List<Step> afterLoop;
        /** review #152-6: the loop bodies (bodyKey) already fast-forwarded on this node's path. */
        Set<String> loopsDone;
        /** engine-caps-1103 (diagnostics only): the apply that made this node (-1 = root). */
        int diagAid = -1;
        /** engine-reach-1107: the frontier's order. */
        double score;
        boolean taken;
        /** sdcc-order-1111 (engineFocus): the unproductive moves this node's lines may still play (-1 = its parent's). */
        int focusLeft = -1;
        /** sdcc-order-1111: what {@link #focusGain} reads of this node, and our permanents the move into it untapped or made. */
        FocusSig fsig;
        Set<Integer> fresh;
    }

    static String bodyKey(List<Step> body) {
        final StringBuilder sb = new StringBuilder();
        for (Step b : body) {
            sb.append(b.loopKey()).append(';');
        }
        return sb.toString();
    }

    private static boolean done(Node n, List<Step> body) {
        return n.loopsDone != null && n.loopsDone.contains(bodyKey(body));
    }

    // ------------------------------------------------------------------ (c) cycles with progress (search-bones-1015)

    /**
     * The monotone counters of a position, each "more is better for us": the opponents' life, library and hand taken
     * negative, their poison, our tokens on the battlefield, the storm count, our life. A loop with progress raises one
     * and lowers none.
     */
    static long[] progress(Game g, Player me) {
        long oppLife = 0, oppLib = 0, oppHand = 0, poison = 0;
        for (Player o : me.getOpponents()) {
            oppLife += o.getLife();
            oppLib += o.getCardsIn(ZoneType.Library).size();
            oppHand += o.getCardsIn(ZoneType.Hand).size();
            poison += o.getPoisonCounters();
        }
        int tokens = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isToken()) {
                tokens++;
            }
        }
        return new long[] {-oppLife, -oppLib, -oppHand, poison, tokens, g.getStack().getSpellsCastThisTurn().size(),
                me.getLife(), me.getManaPool().totalMana(), me.getCardsIn(ZoneType.Hand).size()};
    }

    /** The first this-many entries of {@link #progress} are progress; the rest (mana in pool, hand size) are resources. */
    static final int PROGRESS = 7;

    /** a >= b in every progress counter and > in one. */
    static boolean progressed(long[] a, long[] b) {
        boolean more = false;
        for (int i = 0; i < PROGRESS; i++) {
            if (a[i] < b[i]) {
                return false;
            }
            more |= a[i] > b[i];
        }
        return more;
    }

    /** a >= b in every entry (progress and resources): a position b is no better than a. */
    static boolean dominates(long[] a, long[] b) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] < b[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * A position's key with the monotone counters and the tokens taken out: the turn and phase, each player's hand (ours
     * by name, theirs by size), battlefield non-token permanents by name with their tapped, sick and counter state,
     * graveyard and exile by name, and the top seven of our library in order. Ids and timestamps are left out, so a
     * loop that returns to the same board with more tokens, less opponent life or a higher storm count has one key.
     */
    static String coarseKey(Game g, Player me) {
        final StringBuilder sb = new StringBuilder(1024);
        final PhaseHandler ph = g.getPhaseHandler();
        sb.append(ph.getTurn()).append(ph.getPhase()).append('|');
        for (Player p : g.getPlayers()) {
            sb.append(p == me ? "me" : "op").append('|');
            if (p == me) {
                names(sb, p.getCardsIn(ZoneType.Hand), false);
            } else {
                sb.append("h").append(p.getCardsIn(ZoneType.Hand).size());
            }
            sb.append("|b");
            names(sb, p.getCardsIn(ZoneType.Battlefield), true);
            sb.append("|g");
            names(sb, p.getCardsIn(ZoneType.Graveyard), false);
            sb.append("|x");
            names(sb, p.getCardsIn(ZoneType.Exile), false);
            if (p == me) {
                sb.append("|l");
                int n = 0;
                for (Card c : p.getCardsIn(ZoneType.Library)) {
                    if (n++ >= 7) {
                        break;
                    }
                    sb.append(c.getName()).append(',');
                }
            }
            sb.append(';');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ R2-3: the general loop abstraction (loopMacro)

    /**
     * R2-3: the loop key: the turn and phase, our hand by name, the opponents' hand sizes, and every player's non-token
     * battlefield permanents by name with their tapped, sick, counter and attachment state. The graveyard, exile and
     * library are left out: a loop consumes or fills them (escape fuel, self-mill, a land played from the graveyard), so
     * they are the loop's fuel or output, not its state. A coarse key only proposes a loop: a body that can no longer be
     * played fails on replay and ends the fast-forward.
     */
    static String macroKey(Game g, Player me) {
        final StringBuilder sb = new StringBuilder(512);
        final PhaseHandler ph = g.getPhaseHandler();
        sb.append(ph.getTurn()).append(ph.getPhase()).append('|');
        for (Player p : g.getPlayers()) {
            sb.append(p == me ? "me" : "op").append('|');
            if (p == me) {
                names(sb, p.getCardsIn(ZoneType.Hand), false);
            } else {
                sb.append("h").append(p.getCardsIn(ZoneType.Hand).size());
            }
            sb.append("|b");
            names(sb, p.getCardsIn(ZoneType.Battlefield), true);
            sb.append(';');
        }
        return sb.toString();
    }

    /**
     * R2-3: a's counters dominate b's with a strict gain: no progress counter fell, and either some progress counter rose
     * or the resources (mana in pool, hand) did not fall and one rose (an unbounded-mana or draw loop).
     */
    static boolean macroGain(long[] a, long[] b) {
        boolean prog = false;
        for (int i = 0; i < PROGRESS; i++) {
            if (a[i] < b[i]) {
                return false;
            }
            prog |= a[i] > b[i];
        }
        if (prog) {
            return true;
        }
        for (int i = PROGRESS; i < a.length; i++) {
            if (a[i] < b[i]) {
                return false;
            }
        }
        for (int i = PROGRESS; i < a.length; i++) {
            if (a[i] > b[i]) {
                return true;
            }
        }
        return false;
    }

    /** The {@link #progress} index of our life, mana in pool and hand size (the counters with a ceiling). */
    static final int LIFE = 6, MANA = 7, HAND = 8;

    /**
     * R2-3 (the stop rule): the generic ceiling of each counter, past which more of it earns nothing, from the position
     * at the loop's start. Our life: 1 + max(20, the largest life payment among our cards' abilities, twice the
     * opponents' board power). Our tokens: the tokens now plus their life plus their creatures plus one. Mana: the total mana value of our cards outside the library plus the mana costs of our
     * battlefield abilities, plus twice the opponents' life when any of those has X. Hand: our hand plus library (a draw
     * past it loses). The others (the opponents' life, library, hand and poison, the storm count) have none:
     * they end in a terminal state, a failed repetition or the cap.
     */
    static long[] ceilings(Game g, Player me) {
        return ceilings(g, me, false);
    }

    /** As above; {@code sinks} (loopMacro3): plus a repeatable mana sink's mana once per point of their life. */
    static long[] ceilings(Game g, Player me, boolean sinks) {
        final long[] c = new long[PROGRESS + 2];
        java.util.Arrays.fill(c, Long.MAX_VALUE);
        int payLife = 0, oppPower = 0, oppLife = 0;
        long mana = 0, sink = 0;
        boolean x = false;
        for (Player o : me.getOpponents()) {
            oppLife += Math.max(0, o.getLife());
            for (Card k : o.getCreaturesInPlay()) {
                oppPower += Math.max(0, k.getNetCombatDamage());
            }
        }
        for (ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile,
                ZoneType.Command}) {
            for (Card k : me.getCardsIn(z)) {
                if (z != ZoneType.Battlefield) {
                    mana += Math.max(0, k.getCMC());
                    x |= k.getManaCost() != null && k.getManaCost().countX() > 0;
                }
                for (SpellAbility sa : k.getSpellAbilities()) {
                    if (sa.getPayCosts() == null) {
                        continue;
                    }
                    for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
                        if (part instanceof forge.game.cost.CostPayLife pl) {
                            try {
                                payLife = Math.max(payLife, pl.getAbilityAmount(sa));
                            } catch (RuntimeException e) {
                                // an amount the static read cannot compute: no ceiling from it
                            }
                        }
                    }
                    if (z == ZoneType.Battlefield && !sa.isManaAbility() && sa.getPayCosts().hasManaCost()) {
                        final forge.card.mana.ManaCost mc = sa.getPayCosts().getTotalMana();
                        mana += mc.getCMC();
                        x |= mc.countX() > 0;
                        if (!sa.getPayCosts().hasTapCost() && sa.getPayCosts().getCostParts().stream().noneMatch(
                                p -> p instanceof forge.game.cost.CostSacrifice)) {
                            sink = Math.max(sink, mc.getCMC()); // R3-5: a repeatable mana sink (no tap, no sacrifice)
                        }
                    }
                }
            }
        }
        // our tokens: enough to attack past every blocker for their life at one power each (more earn nothing)
        int oppCreatures = 0;
        for (Player o : me.getOpponents()) {
            oppCreatures += o.getCreaturesInPlay().size();
        }
        int tokens = 0;
        for (Card k : me.getCardsIn(ZoneType.Battlefield)) {
            if (k.isToken()) {
                tokens++;
            }
        }
        c[4] = tokens + oppLife + oppCreatures + 1L;
        c[LIFE] = 1L + Math.max(20, Math.max(payLife, 2L * oppPower));
        // a repeatable mana sink (an activated ability that neither taps nor sacrifices) turns mana into its effect again
        // and again: enough mana for it once per point of their life (and one more) earns value (solver-cap12 round 3)
        c[MANA] = mana + (x ? 2L * oppLife : 0L) + (sinks ? sink * (oppLife + 1L) : 0L);
        c[HAND] = me.getCardsIn(ZoneType.Hand).size() + me.getCardsIn(ZoneType.Library).size();
        return c;
    }

    /** R2-3: a rose over b in some counter that was still below its ceiling (a repetition that is worth playing). */
    static boolean relevantGain(long[] a, long[] b, long[] ceil) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] > b[i] && b[i] < ceil[i]) {
                return true;
            }
        }
        return false;
    }

    private static void names(StringBuilder sb, Iterable<Card> cards, boolean state) {
        final List<String> xs = new ArrayList<>();
        for (Card c : cards) {
            if (state && c.isToken()) {
                continue;
            }
            xs.add(state ? c.getName() + (c.isTapped() ? "T" : "") + (c.isSick() ? "s" : "") + c.getCounters()
                    + (c.getEntityAttachedTo() == null ? "" : "@" + c.getEntityAttachedTo().getName()) : c.getName());
        }
        java.util.Collections.sort(xs);
        sb.append(xs);
    }

    /** (c) the transposition table: coarse key -> the counter vectors seen. */
    private final java.util.Map<String, List<long[]>> table = new java.util.HashMap<>();

    /**
     * owner-misplays-1113 (modeChoice only): the modes chosen for the modal items on the stack, "" when there is none.
     * A move rests with its spell still on the stack, and {@link #coarseKey} does not read the stack, so two variants
     * of one modal cast that differ only in their modes had one key: the second was pruned as dominated by the first,
     * before either had resolved. With mode choice points the pending modes are part of the transposition key.
     */
    static String stackModes(Game g) {
        StringBuilder sb = null;
        for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
            final SpellAbility sa = si.getSpellAbility();
            if (sa == null || sa.getApi() != forge.game.ability.ApiType.Charm) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder("|m");
            }
            sb.append(sa.getHostCard() == null ? "?" : sa.getHostCard().getName()).append(':');
            for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
                sb.append(sub.getSVarInt("CharmOrder")).append(',');
            }
            sb.append(';');
        }
        return sb == null ? "" : sb.toString();
    }

    /**
     * solver-activation-limits-1210: every non-token creature's power and toughness, for the transposition key only.
     * {@link #coarseKey} has no power or toughness, so a pump on one creature and the same pump on another had one key and
     * the second was pruned as dominated (Giant Growth on Wall of Roots pruned Giant Growth on the attacker). The loop
     * keys ({@link Node#coarse}) are unchanged.
     */
    static String bodies(Game g) {
        final List<String> xs = new ArrayList<>();
        for (Card c : g.getCardsIn(ZoneType.Battlefield)) {
            if (c.isCreature() && !c.isToken()) {
                xs.add(c.getController().getId() + c.getName() + c.getNetPower() + "/" + c.getNetToughness());
            }
        }
        java.util.Collections.sort(xs);
        return "|pt" + xs;
    }

    /** (c): true when a seen node dominates this one (it is pruned); else the node is recorded. */
    private boolean seenDominated(Node n) {
        final String k = (lim.modeChoice ? coarseKey(n.g, n.me) + stackModes(n.g) : coarseKey(n.g, n.me)) + bodies(n.g);
        final List<long[]> xs = table.computeIfAbsent(k, x -> new ArrayList<>());
        long[] pv0 = n.pv;
        if (lim.focus) {
            // sdcc-order-1111: the allowance left is one more counter (a node seen with less of it does not dominate)
            pv0 = java.util.Arrays.copyOf(n.pv, n.pv.length + 1);
            pv0[n.pv.length] = focusLeft(n);
        }
        final long[] pv = pv0;
        for (long[] v : xs) {
            if (dominates(v, pv)) {
                return true;
            }
        }
        xs.removeIf(v -> dominates(pv, v));
        xs.add(pv);
        return false;
    }

    /**
     * A copy of a played step for replaying it (a loop's repetition, the repeat-first move): with costChoice (R3-4 b) it
     * forces the choice tokens the step played, so each repetition pays its cost with the same cards (by name); off, a
     * plain copy.
     */
    private Step replayCopy(Step b) {
        final Step c = b.copy();
        if (lim.costChoice && b.cacPlayed != null && !b.cacPlayed.isEmpty()) {
            c.cac = new ArrayList<>(b.cacPlayed);
            c.cacPlayed = null;
        }
        return c;
    }

    /** The k-th ancestor of a node (0 = itself), or null. */
    private static Node ancestor(Node n, int k) {
        Node a = n;
        for (int i = 0; i < k && a != null; i++) {
            a = a.parent;
        }
        return a;
    }

    /**
     * (c): the loop body that ends at {@code child}: its last L moves (L <= 3) repeat the L before them, each repetition
     * made progress, and the body has no pass, attack or REPEAT. Null when there is none.
     */
    private static List<Step> loopBody(Node child, boolean longLoops) {
        final List<Step> p = child.path;
        final int maxLen = longLoops ? p.size() / 2 : 3;
        for (int len = 1; len <= maxLen; len++) {
            if (p.size() < 2 * len) {
                break;
            }
            boolean same = true;
            for (int i = 0; i < len && same; i++) {
                final Step a = p.get(p.size() - len + i), b = p.get(p.size() - 2 * len + i);
                same = !a.pass && a.kind != AbilKind.ATTACK && a.kind != AbilKind.REPEAT && a.loopKey().equals(b.loopKey());
            }
            if (!same) {
                continue;
            }
            final Node a1 = ancestor(child, len), a2 = ancestor(child, 2 * len);
            if (a1 != null && a2 != null && a1.pv != null && a2.pv != null && progressed(child.pv, a1.pv)
                    && progressed(a1.pv, a2.pv)) {
                return new ArrayList<>(p.subList(p.size() - len, p.size()));
            }
        }
        return null;
    }

    /**
     * unified-search-1106 ({@link Limits#longLoops}): the moves back to an ancestor with the same position apart from monotone
     * counters and tokens, with progress over it. One round is enough, and its moves need not look alike. Null when there is none.
     */
    private static List<Step> cycleBody(Node child) {
        final List<Step> p = child.path;
        final String key = child.coarse();
        Node a = child.parent;
        for (int len = 1; a != null && len <= p.size(); len++, a = a.parent) {
            final Step st = p.get(p.size() - len);
            if (st.pass || st.kind == AbilKind.ATTACK || st.kind == AbilKind.REPEAT) {
                return null;
            }
            if (a.pv != null && key.equals(a.coarse()) && progressed(child.pv, a.pv)) {
                return new ArrayList<>(p.subList(p.size() - len, p.size()));
            }
        }
        return null;
    }

    /** engine-reach-1107: the boards (non-token permanents with their state, both sides), the turn and phase, the opponent's hand size. */
    static String boardKey(Game g, Player me) {
        final StringBuilder sb = new StringBuilder(512);
        final PhaseHandler ph = g.getPhaseHandler();
        sb.append(ph.getTurn()).append(ph.getPhase()).append('|');
        for (Player p : g.getPlayers()) {
            sb.append(p == me ? "me" : "op").append('|');
            if (p != me) {
                sb.append("h").append(p.getCardsIn(ZoneType.Hand).size());
            }
            sb.append("|b");
            names(sb, p.getCardsIn(ZoneType.Battlefield), true);
            sb.append(';');
        }
        return sb.toString();
    }

    /** engine-reach-1107: a's hand holds every card (by name, with multiplicity) of b's. */
    private static boolean handCovers(Player a, Player b) {
        final java.util.Map<String, Integer> need = new java.util.HashMap<>();
        for (Card c : b.getCardsIn(ZoneType.Hand)) {
            need.merge(c.getName(), 1, Integer::sum);
        }
        for (Card c : a.getCardsIn(ZoneType.Hand)) {
            need.computeIfPresent(c.getName(), (k, v) -> v > 1 ? v - 1 : null);
        }
        return need.isEmpty();
    }

    /** engine-reach-1107 ({@link Limits#looseCycles}): the moves back to an ancestor that this node covers, with progress. */
    private static List<Step> looseCycleBody(Node child) {
        final List<Step> p = child.path;
        final String key = boardKey(child.g, child.me);
        Node a = child.parent;
        for (int len = 1; a != null && len <= p.size(); len++, a = a.parent) {
            final Step st = p.get(p.size() - len);
            if (st.pass || st.kind == AbilKind.ATTACK || st.kind == AbilKind.REPEAT) {
                return null;
            }
            if (a.pv != null && a.g != null && progressed(child.pv, a.pv) && child.pv[7] >= a.pv[7]
                    && key.equals(boardKey(a.g, a.me)) && handCovers(child.me, a.me)) {
                return new ArrayList<>(p.subList(p.size() - len, p.size()));
            }
        }
        return null;
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): the moves back to an ancestor with the same position (coarse key) whose
     * counters this node's dominate, with more mana in our pool: one round of an unbounded-mana loop.
     */
    private static List<Step> creditBody(Node child) {
        final List<Step> p = child.path;
        final String key = child.coarse();
        Node a = child.parent;
        for (int len = 1; a != null && len <= p.size(); len++, a = a.parent) {
            final Step st = p.get(p.size() - len);
            if (st.pass || st.kind == AbilKind.ATTACK || st.kind == AbilKind.REPEAT) {
                return null;
            }
            if (a.pv != null && child.pv[MANA] > a.pv[MANA] && dominates(child.pv, a.pv) && key.equals(a.coarse())) {
                return new ArrayList<>(p.subList(p.size() - len, p.size()));
            }
        }
        return null;
    }

    /** sdcc-loops-1111: a loop body's steps as copies located by name (the cards a loop moves around are fungible). */
    private static List<Step> byName(List<Step> body) {
        final List<Step> out = new ArrayList<>();
        for (Step b : body) {
            final Step c = b.copy();
            c.byName = true;
            out.add(c);
        }
        return out;
    }

    /** A repetition's gain: progress; with {@link Limits#loopCredit} also mana or cards with no counter lower. */
    private boolean gained(long[] now, long[] before) {
        return lim.loopCredit ? macroGain(now, before) : progressed(now, before);
    }

    /** sdcc-loops-1111: a repetition moved a kill counter (the opponents' life, library or poison). */
    private static boolean killRate(long[] now, long[] prev) {
        return prev != null && (now[0] > prev[0] || now[1] > prev[1] || now[3] > prev[3]);
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): the count of a loop that moves no kill counter and no storm count:
     * where our tokens reach their ceiling, else where the mana in our pool does ({@link #ceilings}), at the measured
     * rate; at most {@link Limits#creditCap}. Any other loop keeps {@link #goalCap}.
     */
    private int creditCap(Node from, long[] now, long[] prev, int reps) {
        final int cap = goalCap(now, prev, reps);
        if (!lim.loopCredit || prev == null || killRate(now, prev) || now[5] > prev[5]) {
            return cap;
        }
        final int idx = now[4] > prev[4] ? 4 : now[MANA] > prev[MANA] ? MANA : -1;
        if (idx < 0) {
            return cap;
        }
        final long[] ceil = ceilings(from.g, from.me, false);
        final long rate = now[idx] - prev[idx];
        final long need = Math.max(0, (ceil[idx] - now[idx] + rate - 1) / rate);
        return (int) Math.min(reps + (long) lim.creditCap, reps + need);
    }

    /** The result of fast-forwarding a loop: a win (its path), or the node after the last repetition that progressed. */
    static final class Forward {
        List<Step> win;
        Node node;
    }

    /**
     * (c): play {@code body} again and again from {@code from} (which ends two repetitions already played) until we win,
     * a body step cannot be played or the game would end otherwise, a repetition makes no progress, the cap, or the
     * budget. The path becomes prefix + REPEAT(body, repetitions) (+ the steps of a winning partial repetition).
     */
    private Forward fastForward(Node from, List<Step> body0, int played) {
        st.loops++;
        // R3-4 (b), costChoice only: each repetition replays the cost cards the body's steps played (off: the steps as is)
        final List<Step> body;
        if (lim.costChoice) {
            body = new ArrayList<>();
            for (Step b : body0) {
                body.add(replayCopy(b));
            }
        } else {
            body = body0;
        }
        final int len = body.size();
        final List<Step> prefix = new ArrayList<>(from.path.subList(0, from.path.size() - played * len));
        int reps = played;
        Node cur = from;
        final Forward f = new Forward();
        if (lim.longLoops) {
            return fastForwardChunks(from, body, prefix, f, played); // unified-search-1106
        }
        // R2-3 (loopMacro): the stop rule's ceilings and loopCap apply to the literal fast-forward too (off: unchanged)
        final long[] ceil = lim.loopMacro ? ceilings(from.g, from.me, lim.loopMacro3) : null;
        final int cap = lim.loopMacro ? lim.loopCap : lim.repeatCap;
        while (reps < cap && !out()) {
            Node next = cur;
            final List<Step> partial = new ArrayList<>();
            boolean failed = false;
            for (Step b : body) {
                final Applied a = apply(next, b);
                st.loopReps++;
                if (a == null) {
                    failed = true;
                    break;
                }
                partial.add(b);
                if (a.won) {
                    final List<Step> win = new ArrayList<>(prefix);
                    win.add(Step.repeat(body, reps));
                    if (partial.size() == len) {
                        win.set(win.size() - 1, Step.repeat(body, reps + 1));
                    } else {
                        win.addAll(partial);
                    }
                    st.loopWins++;
                    f.win = win;
                    return f;
                }
                if (a.child == null) {
                    failed = true;
                    break;
                }
                // bvw-step1-build-1024 (review #11): the loop's live copies count against pathCards with the path: from
                // (the DFS child, held by the returned node's parent link), the last progressed repetition, the step
                // being replaced and the new copy. Past the cap the fast-forward stops at the last full repetition.
                final long live = pathCards + from.cards + (cur != from ? cur.cards : 0) + (next != cur ? next.cards : 0)
                        + a.child.cards;
                if (lim.pathCards > 0 && live > lim.pathCards) {
                    st.pathPrunes++;
                    st.loopCardStops++;
                    failed = true;
                    break;
                }
                st.peakLive = Math.max(st.peakLive, live);
                // No parent link inside the loop: only the returned node needs one (parent = from, below); a chain of
                // links kept every repetition's game copy alive until the loop ended.
                a.child.pv = progress(a.child.g, a.child.me);
                a.child.passed = next.passed;
                next = a.child;
            }
            if (failed || !progressed(next.pv, cur.pv) || ceil != null && !relevantGain(next.pv, cur.pv, ceil)) {
                break;
            }
            cur = next;
            reps++;
            if (lethalPastBlockers(cur)) {
                // enough attackers for the opponent's life past their blockers: stop here, so the next node's first
                // move is the attack (its own lethal check), not 64 repetitions and a slow combat with every token
                break;
            }
        }
        // the node after the last repetition that progressed: a REPEAT move to go on from
        final Node n = new Node();
        n.g = cur.g;
        n.cards = cur.cards;
        n.me = cur.me;
        n.ids = cur.ids;
        n.turn = cur.turn;
        n.passed = cur.passed;
        n.parent = from;
        n.pv = cur.pv;
        n.path.addAll(prefix);
        n.path.add(Step.repeat(body, reps));
        f.node = n;
        return f;
    }

    /**
     * R2-3: the loop that ends at {@code child}: the nearest ancestor on this turn's path, up to {@link Limits#loopWindow}
     * moves back with no pass, attack or REPEAT between, whose {@link #macroKey} equals the child's and whose counters the
     * child's dominate with a strict gain worth having ({@link #macroGain}, {@link #relevantGain}). Returns the body (the
     * moves between them; one repetition is already played) or null.
     */
    private List<Step> macroBody(Node child, long[] ceil) {
        final List<Step> p = child.path;
        Node a = child.parent;
        for (int len = 1; len <= lim.loopWindow && a != null && len <= p.size(); len++, a = a.parent) {
            final Step s = p.get(p.size() - len);
            if (s.pass || s.kind == AbilKind.ATTACK || s.kind == AbilKind.REPEAT || a.turn != child.turn
                    || a.afterLoop != null) {
                return null;
            }
            if (a.mk != null && a.pv != null && a.mk.equals(child.mk) && macroGain(child.pv, a.pv)
                    && relevantGain(child.pv, a.pv, ceil)) {
                return new ArrayList<>(p.subList(p.size() - len, p.size()));
            }
        }
        return null;
    }

    /**
     * R2-3: play {@code body} again and again from {@code from} (which ends one repetition) until we win, a body step
     * cannot be played, a repetition gains nothing below the ceilings (the stop rule), {@link Limits#loopCap} or the
     * budget. Returns a win, or the checkpoint nodes (2, 4, 8, ... repetitions and the last; the largest first), each
     * with path prefix + REPEAT(body, n) and the body to drop from its moves (the outlet search).
     */
    private Object macroForward(Node from, List<Step> body0, long[] ceil) {
        st.loops++;
        // review #152-4: the body's own copies (the path's steps are shared with sibling subtrees), located by name (the
        // cards a loop moves around are fungible; Follower.locate)
        final List<Step> body = new ArrayList<>();
        for (Step b : body0) {
            final Step c = replayCopy(b);
            c.byName = true;
            body.add(c);
        }
        final int len = body.size();
        final List<Step> prefix = new ArrayList<>(from.path.subList(0, from.path.size() - len));
        int reps = 1;
        Node cur = from;
        final List<Node> marks = new ArrayList<>();
        final List<Integer> markReps = new ArrayList<>();
        while (reps < lim.loopCap && !out()) {
            Node next = cur;
            final List<Step> partial = new ArrayList<>();
            boolean failed = false;
            for (Step b : body) {
                final Applied a = apply(next, b);
                st.loopReps++;
                if (a == null) {
                    failed = true;
                    break;
                }
                partial.add(b);
                if (a.won) {
                    final List<Step> win = new ArrayList<>(prefix);
                    if (partial.size() == len) {
                        win.add(Step.repeat(body, reps + 1));
                    } else {
                        win.add(Step.repeat(body, reps));
                        win.addAll(partial);
                    }
                    st.loopWins++;
                    return win;
                }
                if (a.child == null) {
                    failed = true;
                    break;
                }
                final long live = pathCards + from.cards + (cur != from ? cur.cards : 0) + (next != cur ? next.cards : 0)
                        + a.child.cards + marksCards(marks) - (marks.contains(cur) ? cur.cards : 0);
                if (lim.pathCards > 0 && live > lim.pathCards) {
                    st.pathPrunes++;
                    st.loopCardStops++;
                    failed = true;
                    break;
                }
                st.peakLive = Math.max(st.peakLive, live);
                a.child.pv = progress(a.child.g, a.child.me);
                a.child.passed = next.passed;
                next = a.child;
            }
            if (failed || !macroGain(next.pv, cur.pv) || !relevantGain(next.pv, cur.pv, ceil)) {
                break;
            }
            cur = next;
            reps++;
            if (Integer.bitCount(reps) == 1) {
                marks.add(cur);
                markReps.add(reps);
                // review #152-5: every power of two is kept (N = 2, 4, ... stay searchable; their copies count in
                // the path-card guard above and while the checkpoints are searched)
            }
            if (lethalPastBlockers(cur)) {
                break;
            }
        }
        if (marks.isEmpty() || marks.get(marks.size() - 1) != cur) {
            marks.add(cur);
            markReps.add(reps);
        }
        final List<Node> outNodes = new ArrayList<>();
        for (int i = marks.size() - 1; i >= 0; i--) {
            final Node c = marks.get(i);
            final int r = markReps.get(i);
            if (r <= 1) {
                continue; // one repetition is the DFS child itself
            }
            final Node n = new Node();
            n.g = c.g;
            n.cards = c.cards;
            n.me = c.me;
            n.ids = c.ids;
            n.turn = c.turn;
            n.passed = c.passed;
            n.parent = from;
            n.pv = c.pv;
            n.mk = macroKey(c.g, c.me);
            n.afterLoop = body;
            n.path.addAll(prefix);
            n.path.add(Step.repeat(body, r));
            outNodes.add(n);
        }
        return outNodes;
    }

    private static long marksCards(List<Node> marks) {
        long n = 0;
        for (Node m : marks) {
            n += m.cards;
        }
        return n;
    }

    /**
     * unified-search-1106 ({@link Limits#longLoops}): as {@link #fastForward}, playing chunks of repetitions on one copy, the
     * chunk doubling while nothing fails. A chunk that fails is dropped: the search goes on from the last whole chunk with
     * a chunk of one. The count stops where the goal is met at the body's measured rate, or at the budget.
     */
    private Forward fastForwardChunks(Node from, List<Step> body, List<Step> prefix, Forward f, int played) {
        final int len = body.size();
        final Node a1 = ancestor(from, len);
        int reps = played;
        Node cur = from;
        int chunk = 1;
        int cap = creditCap(from, from.pv, a1 == null ? null : a1.pv, reps); // sdcc-loops-1111 (off: goalCap)
        // sdcc-loops-1111: a loop that only adds mana or tokens (its count is creditCap's) has its outlet after the count
        // (the sink search, the pass and attack): none is searched at the doublings
        final boolean manaOnly = lim.loopCredit && a1 != null && a1.pv != null && !killRate(from.pv, a1.pv)
                && from.pv[5] <= a1.pv[5] && (from.pv[4] > a1.pv[4] || from.pv[MANA] > a1.pv[MANA]);
        Node lowNode = cur; // loop-exec-1107 (loopBisect): the last count whose outlet search found no win
        int lowReps = reps;
        while (reps < cap && !out()) {
            Node next = cur;
            int done = 0;
            boolean failed = false;
            final int want = Math.min(chunk, cap - reps);
            long[] before = cur.pv;
            chunkLoop:
            for (int r = 0; r < want; r++) {
                final List<Step> partial = new ArrayList<>();
                for (Step b : body) {
                    final Applied a = apply(next, b, next != cur);
                    st.loopReps++;
                    if (a == null) {
                        failed = true;
                        break chunkLoop;
                    }
                    if (TRACE && a.child == null && !a.won) {
                        ForcedWinSolver.receipt("FW_ENGINE chunk step " + b + " no child: " + a.why);
                    }
                    partial.add(b);
                    if (a.won) {
                        final List<Step> win = new ArrayList<>(prefix);
                        win.add(Step.repeat(body, reps + done));
                        if (partial.size() == len) {
                            win.set(win.size() - 1, Step.repeat(body, reps + done + 1));
                        } else {
                            win.addAll(partial);
                        }
                        st.loopWins++;
                        f.win = win;
                        return f;
                    }
                    if (a.child == null) {
                        failed = true;
                        break chunkLoop;
                    }
                    a.child.parent = from;
                    a.child.pv = progress(a.child.g, a.child.me);
                    a.child.passed = next.passed;
                    next = a.child;
                }
                if (!gained(next.pv, before)) {
                    failed = true;
                    break;
                }
                before = next.pv;
                done++;
                if (lethalPastBlockers(next)) {
                    cap = reps + done; // as the plain fast-forward: stop here, the next node's first move is the attack
                    break;
                }
            }
            if (TRACE) {
                ForcedWinSolver.receipt("FW_ENGINE chunk reps=" + reps + " want=" + want + " done=" + done + " failed=" + failed + " err=" + lastError
                        + " pv=" + java.util.Arrays.toString(next.pv) + " before=" + java.util.Arrays.toString(before));
            }
            if (failed) {
                if (chunk == 1) {
                    break;
                }
                chunk = 1;
                continue;
            }
            cur = next;
            reps += done;
            chunk *= 2;
            if (lim.loopOutlets && reps < cap && !manaOnly && !(lim.loopCredit && inOutlet)) {
                List<Step> win = outletSearch(cur, from, prefix, body, reps);
                if (win != null) {
                    if (lim.loopBisect) {
                        win = bisect(lowNode, lowReps, reps, win, from, prefix, body); // loop-exec-1107
                    }
                    st.loopWins++;
                    f.win = win;
                    return f;
                }
                lowNode = cur;
                lowReps = reps;
            }
        }
        final Node n = new Node();
        n.g = cur.g;
        n.cards = cur.cards;
        n.me = cur.me;
        n.ids = cur.ids;
        n.turn = cur.turn;
        n.passed = cur.passed;
        n.parent = from;
        n.pv = cur.pv;
        n.path.addAll(prefix);
        n.path.add(Step.repeat(body, reps));
        f.node = n;
        return f;
    }

    /**
     * engine-reach-1107 ({@link Limits#loopOutlets}): a small search from a loop's position at this count, with the body's moves
     * left out at its first ply. A found win that fails verify counts as none. The game of {@code cur} is copied, not played on.
     */
    private List<Step> outletSearch(Node cur, Node from, List<Step> prefix, List<Step> body, int reps) {
        final Node n = new Node();
        n.g = cur.g;
        n.me = cur.me;
        n.ids = cur.ids;
        n.turn = cur.turn;
        n.passed = cur.passed;
        n.parent = from;
        n.pv = cur.pv;
        n.path.addAll(prefix);
        n.path.add(Step.repeat(body, reps));
        final int nodes = lim.nodes;
        final Set<String> skip = outletSkip;
        final java.util.Map<String, List<long[]>> keep = new java.util.HashMap<>(table);
        lim.nodes = Math.min(nodes, st.nodes + lim.outletNodes);
        final boolean nested = inOutlet;
        inOutlet = true;
        outletSkip = new HashSet<>();
        for (Step b : body) {
            outletSkip.add(b.kind + "|" + b.hostId + "|" + b.desc);
        }
        try {
            return dfs(n, 0);
        } finally {
            inOutlet = nested;
            lim.nodes = nodes;
            outletSkip = skip;
            table.clear();
            table.putAll(keep);
            forge.util.IdScope.install(cloneScope(cur.ids));
        }
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): the sinks of a mana loop, from the position its fast-forward reached:
     * a search whose first ply is only the moves that pay an X above zero, with {@link Limits#sinkNodes} nodes. Inside it
     * only a loop that moves a kill counter is fast-forwarded (as in an outlet search). The node's game is copied, not
     * played on.
     */
    private List<Step> sinkSearch(Node n) {
        final int nodes = lim.nodes;
        final java.util.Map<String, List<long[]>> keep = new java.util.HashMap<>(table);
        lim.nodes = Math.min(nodes, st.nodes + lim.sinkNodes);
        inOutlet = true;
        sinkPly = true;
        try {
            return dfs(n, 0);
        } finally {
            sinkPly = false;
            inOutlet = false;
            lim.nodes = nodes;
            table.clear();
            table.putAll(keep);
            forge.util.IdScope.install(cloneScope(n.ids));
        }
    }

    /** sdcc-loops-1111: the next node's moves are a sink search's first ply (X above zero only). */
    private boolean sinkPly;
    /** sdcc-loops-1111: the next node's only move is PASS ({@link #passSwing}). */
    private boolean passPly;

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): after a loop that made creature tokens, when our creatures' power
     * covers the opponent's life past one blocker each of theirs: pass the turn and search our next main phase (the
     * attack is its first move), three nodes. Also in the this-turn pass: the loop's kill is the attack a turn later.
     */
    private List<Step> passSwing(Node n) {
        if (n.passed || !lethalNextTurn(n)) {
            return null;
        }
        // sdcc-integ2-1111: tokens that can attack at once (haste) win by the line's own attack this turn, as with the
        // key off; a pass would leave that attack to whoever declares for the seat (and the tokens may not last the turn)
        final List<Step> now = swingNow(n);
        if (now != null) {
            return now;
        }
        final int nodes = lim.nodes;
        final boolean pass = lim.passTurn;
        final java.util.Map<String, List<long[]>> keep = new java.util.HashMap<>(table);
        lim.nodes = Math.min(nodes, st.nodes + 3);
        lim.passTurn = true;
        inOutlet = true;
        passPly = true;
        try {
            return dfs(n, 0);
        } finally {
            passPly = false;
            inOutlet = false;
            lim.passTurn = pass;
            lim.nodes = nodes;
            table.clear();
            table.putAll(keep);
        }
    }

    /** sdcc-integ2-1111: the next node's only move is the attack ({@link #swingNow}). */
    private boolean attackPly;

    /**
     * sdcc-integ2-1111 ({@link Limits#loopCredit}): after a loop that made creature tokens, the attack alone, this turn
     * (the root and one node after it). Null when there is no attack or it does not win.
     */
    private List<Step> swingNow(Node n) {
        final int nodes = lim.nodes;
        final boolean pass = lim.passTurn;
        final java.util.Map<String, List<long[]>> keep = new java.util.HashMap<>(table);
        lim.nodes = Math.min(nodes, st.nodes + 2);
        lim.passTurn = false;
        inOutlet = true;
        attackPly = true;
        try {
            return dfs(n, 0);
        } finally {
            attackPly = false;
            inOutlet = false;
            lim.passTurn = pass;
            lim.nodes = nodes;
            table.clear();
            table.putAll(keep);
        }
    }

    /**
     * sdcc-loopclose-1119 ({@link Limits#loopCloseFirst}; off: false): whether the applied move {@code mv} (Forge AI's own
     * trigger target) is searched after its variant aimed at the move's own host: the key on, no forced target yet, not
     * a win, not led already, and the host's ref among the variants the move gets anyway (a reorder, never one more).
     * A refused (harmful) host variant is counted once per move.
     */
    private boolean closeLead(Step mv, Applied a, Set<Step> closeLed) {
        if (!lim.loopCloseFirst || a.won || mv.triggerRef != null || closeLed.contains(mv)) {
            return false;
        }
        if (a.closeRef == null) {
            if (a.closeHarm) {
                st.closeGuarded++;
                closeLed.add(mv);
            }
            return false;
        }
        final int idx = a.triggerCandidates.indexOf(a.closeRef);
        if (idx < 0 || idx >= (lim.triggerTargets ? lim.triggerVariants : lim.targetVariants)) {
            return false;
        }
        closeLed.add(mv);
        st.closeFirst++;
        return true;
    }

    /**
     * sdcc-multitarget-loop-1119 ({@link Limits#loopLethalFirst}): at a loop's lethal count ({@link #lethalPastBlockers}),
     * the attack alone (the node and the one after it), tried even when the root pass move's node share or the search's
     * node cap is spent: two nodes at most, still inside the wall and the decision's Forge AI work. The outlet searches at
     * the earlier doublings could spend the share just before the count that wins. The win is verified as every win.
     */
    private List<Step> lethalAttack(Node n) {
        final long shareN = shareNodes, shareS = shareSteps;
        final int nodes = lim.nodes;
        final boolean pass = lim.passTurn, outlet = inOutlet;
        final java.util.Map<String, List<long[]>> keep = new java.util.HashMap<>(table);
        shareNodes = Long.MAX_VALUE;
        shareSteps = Long.MAX_VALUE;
        lim.nodes = st.nodes + 2;
        lim.passTurn = false;
        inOutlet = true;
        attackPly = true;
        st.lethalAttacks++;
        try {
            final List<Step> w = dfs(n, 0);
            if (w != null) {
                st.lethalWins++;
            }
            return w;
        } finally {
            attackPly = false;
            inOutlet = outlet;
            lim.passTurn = pass;
            lim.nodes = nodes;
            shareNodes = shareN;
            shareSteps = shareS;
            table.clear();
            table.putAll(keep);
        }
    }

    /** sdcc-loops-1111: our creatures' power, less the strongest one per creature of the opponent's, covers their life. */
    private static boolean lethalNextTurn(Node n) {
        Player opp = null;
        for (Player o : n.me.getOpponents()) {
            opp = o;
        }
        if (opp == null) {
            return false;
        }
        final List<Integer> pw = new ArrayList<>();
        for (Card c : n.me.getCreaturesInPlay()) {
            pw.add(Math.max(0, c.getNetCombatDamage()));
        }
        pw.sort(java.util.Collections.reverseOrder());
        int power = 0;
        for (int i = opp.getCreaturesInPlay().size(); i < pw.size(); i++) {
            power += pw.get(i);
        }
        return power >= opp.getLife();
    }

    // ------------------------------------------------------------------ loop-exec-1107: loop counts by search

    /**
     * loop-exec-1107: {@code k} more repetitions of {@code body} from {@code start}, each with progress; the game of
     * {@code start} is copied, not played on. Null when a step fails, ends the game, or a repetition makes no progress.
     */
    private Node advance(Node start, Node from, List<Step> body, int k) {
        Node next = start;
        long[] before = start.pv != null ? start.pv : progress(start.g, start.me);
        for (int r = 0; r < k; r++) {
            for (Step b : body) {
                final Applied a = apply(next, b, next != start);
                st.loopReps++;
                if (a == null || a.won || a.child == null) {
                    return null;
                }
                a.child.parent = from;
                a.child.pv = progress(a.child.g, a.child.me);
                a.child.passed = next.passed;
                next = a.child;
            }
            if (!gained(next.pv, before)) {
                return null;
            }
            before = next.pv;
        }
        return next;
    }

    /**
     * loop-exec-1107 ({@link Limits#loopBisect}): the outlet search found no win at {@code lo} repetitions (position
     * {@code low}) and {@code hiWin} at {@code hi}. Bisect the counts between with the same outlet search; the smallest
     * winning count's line, or {@code hiWin} when the budget or a step stops the bisection.
     */
    private List<Step> bisect(Node low, int lo, int hi, List<Step> hiWin, Node from, List<Step> prefix, List<Step> body) {
        List<Step> best = hiWin;
        Node base = low;
        int baseReps = lo;
        while (hi - lo > 1 && !out()) {
            final int mid = (lo + hi) >>> 1;
            final Node m = advance(base, from, body, mid - baseReps);
            if (m == null) {
                break;
            }
            st.bisects++;
            final List<Step> w = outletSearch(m, from, prefix, body, mid);
            if (w != null) {
                hi = mid;
                best = w;
            } else {
                lo = mid;
                base = m;
                baseReps = mid;
            }
        }
        if (TRACE) {
            ForcedWinSolver.receipt("FW_ENGINE bisect lo=" + lo + " hi=" + hi + " line=" + best);
        }
        return best;
    }

    /** loop-exec-1107 ({@link Limits#loopHoist}): (node, rotation) pairs a hoisted fast-forward has tried. */
    private final Set<String> hoisted = new HashSet<>();

    /**
     * loop-exec-1107 ({@link Limits#loopHoist}): a loop found at {@code child} (its body, played {@code played} times on the
     * path) that fast-forwarded with no win, tried from each earlier node of the path, root first. A node takes each
     * rotation of the body whose first step it can play. Returns a winning line from the root, or null.
     */
    private List<Step> hoist(Node child, List<Step> body, int played) {
        final Node start = ancestor(child, played * body.size());
        if (start == null) {
            return null;
        }
        final List<Node> chain = new ArrayList<>();
        for (Node a = start.parent; a != null; a = a.parent) {
            chain.add(0, a);
        }
        for (Node a : chain) {
            if (a.g == null) {
                continue;
            }
            for (int rot = 0; rot < body.size(); rot++) {
                if (out() || st.hoists >= lim.hoistMax) {
                    return null;
                }
                final List<Step> r = new ArrayList<>(body.subList(rot, body.size()));
                r.addAll(body.subList(0, rot));
                if (!hoisted.add(System.identityHashCode(a) + "@" + a.path.size() + "|" + Step.repeat(r, 1).loopKey())) {
                    continue;
                }
                forge.util.IdScope.install(cloneScope(a.ids));
                if (ForcedWinSolver.Follower.locate(a.g, a.me, r.get(0)) == null) {
                    continue;
                }
                for (List<Step> v : triggerVariants(a, r)) {
                    if (out() || st.hoists >= lim.hoistMax) {
                        return null;
                    }
                    st.hoists++;
                    final List<Step> win = hoistForward(a, v);
                    if (TRACE) {
                        ForcedWinSolver.receipt("FW_ENGINE hoist at=" + a.path + " body=" + v + " win=" + (win != null));
                    }
                    if (win != null) {
                        st.hoistWins++;
                        return win;
                    }
                }
            }
        }
        return null;
    }

    /**
     * loop-exec-1107: the body as found, then the body with forced targets for the targeting triggers its steps cause from
     * {@code a} (one repetition played on a copy: each step's trigger candidates, at most {@link Limits#triggerVariants}
     * variants in all). A body found after its trigger was already set elsewhere on the path keeps its own targets.
     */
    private List<List<Step>> triggerVariants(Node a, List<Step> body) {
        final List<List<Step>> out = new ArrayList<>();
        out.add(body);
        final List<List<String>> cands = new ArrayList<>();
        Node next = a;
        for (Step b : body) {
            final Applied ap = apply(next, b, next != a);
            st.loopReps++;
            if (ap == null || ap.won || ap.child == null) {
                break;
            }
            cands.add(b.triggerRef == null ? ap.triggerCandidates : List.of());
            next = ap.child;
        }
        forge.util.IdScope.install(cloneScope(a.ids));
        final int cap = Math.max(1, lim.triggerVariants);
        List<List<Step>> partial = new ArrayList<>();
        partial.add(new ArrayList<>());
        boolean any = false;
        for (int i = 0; i < body.size(); i++) {
            final List<String> cs = i < cands.size() ? cands.get(i) : List.of();
            final List<List<Step>> grown = new ArrayList<>();
            for (List<Step> p : partial) {
                if (cs.isEmpty()) {
                    final List<Step> q = new ArrayList<>(p);
                    q.add(body.get(i));
                    grown.add(q);
                    continue;
                }
                for (String ref : cs) {
                    if (grown.size() >= cap) {
                        break;
                    }
                    final Step v = body.get(i).copy();
                    v.triggerRef = ref;
                    final List<Step> q = new ArrayList<>(p);
                    q.add(v);
                    grown.add(q);
                    any = true;
                }
            }
            partial = grown;
        }
        if (any) {
            out.addAll(partial);
        }
        return out;
    }

    /**
     * loop-exec-1107: {@code body} repeated from {@code a} in doubling chunks, each repetition with progress, an outlet search
     * at each doubling (bisected under {@link Limits#loopBisect}). A win, or null at the cap, the budget or a failed step.
     */
    private List<Step> hoistForward(Node a, List<Step> body) {
        final List<Step> prefix = new ArrayList<>(a.path);
        Node cur = a;
        if (cur.pv == null) {
            cur.pv = progress(cur.g, cur.me);
        }
        Node lowNode = cur;
        int lowReps = 0, reps = 0, chunk = 1;
        // sdcc-loops-1111 (loopCredit; off: the cap is repeatCap and manaOnly stays false): a loop that only adds mana or
        // tokens runs to creditCap's count with no outlet search at the doublings; its outlet is tried once, after
        int cap = lim.repeatCap;
        boolean manaOnly = false;
        boolean lethalTried = false; // sdcc-multitarget-loop-1119 (loopLethalFirst)
        final long[] start = cur.pv;
        try {
        while (reps < cap && !out()) {
            final int want = Math.min(chunk, cap - reps);
            Node next = cur;
            long[] before = cur.pv;
            int done = 0;
            boolean failed = false;
            chunkLoop:
            for (int r = 0; r < want; r++) {
                final List<Step> partial = new ArrayList<>();
                for (Step b : body) {
                    final Applied ap = apply(next, b, next != cur);
                    st.loopReps++;
                    if (ap == null) {
                        failed = true;
                        break chunkLoop;
                    }
                    partial.add(b);
                    if (ap.won) {
                        final List<Step> win = new ArrayList<>(prefix);
                        if (reps + done > 0) {
                            win.add(Step.repeat(body, reps + done));
                        }
                        win.addAll(partial);
                        return lim.verify == null || lim.verify.test(win) ? win : null;
                    }
                    if (ap.child == null) {
                        failed = true;
                        break chunkLoop;
                    }
                    ap.child.parent = a;
                    ap.child.pv = progress(ap.child.g, ap.child.me);
                    ap.child.passed = next.passed;
                    next = ap.child;
                }
                if (!gained(next.pv, before)) {
                    failed = true;
                    break;
                }
                before = next.pv;
                done++;
            }
            if (TRACE) {
                ForcedWinSolver.receipt("FW_ENGINE hoist chunk reps=" + reps + " want=" + want + " done=" + done + " failed=" + failed
                        + " err=" + lastError + " pv=" + java.util.Arrays.toString(next.pv));
            }
            if (failed) {
                if (chunk == 1) {
                    break;
                }
                chunk = 1;
                continue;
            }
            cur = next;
            reps += done;
            chunk *= 2;
            if (lim.loopCredit && reps == done) {
                manaOnly = !killRate(cur.pv, start) && cur.pv[5] <= start[5]
                        && (cur.pv[4] > start[4] || cur.pv[MANA] > start[MANA]);
                if (manaOnly) {
                    final long[] rate = new long[cur.pv.length];
                    for (int i = 0; i < rate.length; i++) {
                        rate[i] = cur.pv[i] - (cur.pv[i] - start[i]) / done; // the position one repetition earlier
                    }
                    cap = creditCap(a, cur.pv, rate, reps);
                }
            }
            if (manaOnly) {
                continue;
            }
            if (lim.loopLethalFirst && !lethalTried && lethalPastBlockers(cur)) {
                // sdcc-multitarget-loop-1119: at the first doubling whose attackers are lethal past blockers, the attack alone
                // first (two nodes); no win leaves the doublings and their outlet searches as before
                lethalTried = true;
                final List<Step> now = lethalAttack(loopNode(cur, a, prefix, body, reps));
                forge.util.IdScope.install(cloneScope(cur.ids));
                if (now != null) {
                    return now;
                }
            }
            List<Step> win = outletSearch(cur, a, prefix, body, reps);
            if (win != null) {
                if (lim.loopBisect) {
                    win = bisect(lowNode, lowReps, reps, win, a, prefix, body);
                }
                return win;
            }
            lowNode = cur;
            lowReps = reps;
        }
        if (manaOnly && reps > 0 && cur != a && !out()) {
            final Node n = loopNode(cur, a, prefix, body, reps);
            List<Step> win = cur.pv[4] > start[4] ? passSwing(n) : null;
            if (win == null && cur.pv[MANA] > start[MANA] && !out()) {
                win = sinkSearch(n);
            }
            return win;
        }
        return null;
        } finally {
            if (lim.loopCredit) {
                forge.util.IdScope.install(cloneScope(a.ids));
            }
        }
    }

    /** sdcc-loops-1111: the node after {@code reps} repetitions of a loop from {@code from} (the game of {@code cur}). */
    private static Node loopNode(Node cur, Node from, List<Step> prefix, List<Step> body, int reps) {
        final Node n = new Node();
        n.g = cur.g;
        n.cards = cur.cards;
        n.me = cur.me;
        n.ids = cur.ids;
        n.turn = cur.turn;
        n.passed = cur.passed;
        n.parent = from;
        n.pv = cur.pv;
        n.path.addAll(prefix);
        n.path.add(Step.repeat(body, reps));
        return n;
    }

    /** engine-reach-1107: the moves a {@link #outletSearch} leaves out at its first ply (null = none). */
    private Set<String> outletSkip;
    /** engine-reach-1107: inside an outlet search no loop is fast-forwarded. */
    private boolean inOutlet;

    /** The repetitions at which the opponent's life, library or poison is done at this rate, past {@code reps}; else the cap. */
    private int goalCap(long[] now, long[] prev, int reps) {
        if (prev == null) {
            return lim.repeatCap;
        }
        long need = Long.MAX_VALUE;
        final long[] left = {-now[0], -now[1], 10 - now[3]};
        final long[] rate = {now[0] - prev[0], now[1] - prev[1], now[3] - prev[3]};
        for (int i = 0; i < 3; i++) {
            if (rate[i] > 0) {
                need = Math.min(need, (left[i] + rate[i] - 1) / rate[i]);
            }
        }
        return need == Long.MAX_VALUE ? lim.repeatCap : (int) Math.min(Integer.MAX_VALUE / 2, reps + need + 1);
    }

    private final Limits lim;
    private final Stats st;
    private final long deadline;
    private final long seed;
    private final Set<String> seen = new HashSet<>();
    private int startTurn;
    /** bvw-step1-build-1024: the move steps when this search began, and which budget stopped it (diagnostics). */
    private long stepBase, cardBase, pathCards;
    private boolean stoppedByTime, stoppedByCap, stoppedByLifetime;
    /** coverage-fix-1102 (diagnostics only): the counter that stopped the search, its value and limit. */
    private String capWhy;
    private long capValue, capLimit;

    private void capAt(final String why, final long value, final long limit) {
        stoppedByCap = true;
        if (capWhy == null) {
            capWhy = why;
            capValue = value;
            capLimit = limit;
        }
    }
    // ------------------------------------------------------------------ engine-caps-1103: diagnostics only (off = never read)

    /** -Dforge.ai.forcedWin.engineDiag=PREFIX: one JSON line per search / node / apply / prune to PREFIX-thread.jsonl. */
    static final String DIAG = System.getProperty("forge.ai.forcedWin.engineDiag");
    private static final ThreadLocal<java.io.PrintWriter> DIAG_OUT = new ThreadLocal<>();
    private static final AtomicInteger DIAG_SID = new AtomicInteger();
    private int diagSid, diagAids, diagPass = 1;
    private final java.util.Map<String, Integer> diagExact = new java.util.HashMap<>();
    private final java.util.Map<String, Integer> diagCoarse = new java.util.HashMap<>();

    static void diag(String json) {
        if (DIAG == null) {
            return;
        }
        java.io.PrintWriter w = DIAG_OUT.get();
        if (w == null) {
            try {
                w = new java.io.PrintWriter(new java.io.BufferedWriter(new java.io.FileWriter(DIAG + "-"
                        + Thread.currentThread().getId() + ".jsonl", true)), true);
            } catch (java.io.IOException e) {
                return;
            }
            DIAG_OUT.set(w);
        }
        w.println(json);
    }

    static String jq(Object o) {
        final String x = String.valueOf(o);
        final StringBuilder b = new StringBuilder(x.length() + 2).append('"');
        for (int i = 0; i < x.length() && i < 400; i++) {
            final char c = x.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\');
            }
            b.append(c < 32 ? ' ' : c);
        }
        return b.append('"').toString();
    }

    /** bvw-step1-build-1024 (review #10): the current pass's node budget and the node count when it began. */
    private int passCap;
    private long passStart;
    /**
     * solver-gaps-1104 (enginePassFirst): while a pass move of the root is searched in the turn-crossing pass, its
     * subtree's node and step share (a third of the pass's budgets each); Long.MAX_VALUE = none. A share stop is a cap only
     * when the search ends without a line ({@link #shareHit}).
     */
    private long shareNodes = Long.MAX_VALUE, shareSteps = Long.MAX_VALUE;
    /** solver-gaps-1104 (enginePassScale with passBudget): the current pass's step and card budget multiplier. */
    private int budgetScale = 1;
    private boolean shareHit;
    /** solver-gaps-1104 (engineAltLines): the winning lines found so far, in order (first = the line returned). */
    final List<List<Step>> alts = new ArrayList<>();

    /** solver-gaps-1104: a winning path: returned at once (off), or recorded and returned once altLines are found. */
    private List<Step> won(List<Step> path) {
        if (lim.altLines <= 0) {
            return path;
        }
        final String k = path.toString();
        boolean dup = false;
        for (List<Step> x : alts) {
            dup |= x.toString().equals(k);
        }
        if (!dup) {
            alts.add(path);
        }
        return alts.size() >= lim.altLines ? alts.get(0) : null;
    }

    /**
     * unified-search-1106 (engineVerify): a winning path that must also win in another library world ({@link Limits#verify});
     * refuted, the node's id scope is installed again and the search goes on. Then as {@link #won}.
     */
    private List<Step> wonVerified(List<Step> path, Node node) {
        if (lim.verify != null && !lim.verify.test(path)) {
            st.refutedWins++;
            forge.util.IdScope.install(cloneScope(node.ids));
            return null;
        }
        return won(path);
    }

    /** solver-gaps-1104: descend into a root pass move's subtree under its share (enginePassFirst), else plainly. */
    private List<Step> descendShared(Node node, Step mv, Applied a, int depth, List<Applied> luck, int libHere) {
        if (depth != 0 || !lim.passFirst || !lim.passTurn || !mv.pass) {
            return descend(node, mv, a, depth, luck, libHere);
        }
        shareNodes = st.nodes + Math.max(1, passCap / 3);
        shareSteps = lim.totalSteps > 0 ? st.steps - stepBase + Math.max(1, (long) lim.totalSteps * budgetScale / 3)
                : Long.MAX_VALUE;
        try {
            return descend(node, mv, a, depth, luck, libHere);
        } finally {
            shareNodes = Long.MAX_VALUE;
            shareSteps = Long.MAX_VALUE;
        }
    }
    /**
     * Part B (solver-gaps-1015): when not null, the search also keeps this turn's non-winning lines with the best static
     * value of the position they reach (Forge's GameStateEvaluator), as likely-win candidates.
     */
    private List<Cand> collect;
    private int keep;
    private final GameStateEvaluator evaluator = new GameStateEvaluator();

    /** A likely-win candidate: a path of this turn's moves and the static value of the position it reaches. */
    static final class Cand {
        final List<Step> path;
        final int score;
        final String key;

        Cand(List<Step> path, int score, String key) {
            this.path = path;
            this.score = score;
            this.key = key;
        }
    }

    private ForcedWinEngine(Limits lim, Stats st, long deadline, long seed) {
        this.lim = lim;
        this.st = st;
        this.deadline = deadline;
        this.seed = seed;
    }

    /** A this-turn win from the live position (our main-phase priority, empty stack), or null. Never throws. */
    static Line search(Game live, Player liveMe, Limits lim, Stats st, long deadline, long seed) {
        return search(live, liveMe, lim, st, deadline, seed, null, 0);
    }

    /**
     * As {@link #search(Game, Player, Limits, Stats, long, long)}; with {@code likelyOut} (Part B) also the best
     * {@code keep} non-winning lines of this turn whose position values beat the root's, best first.
     */
    static Line search(Game live, Player liveMe, Limits lim, Stats st, long deadline, long seed, List<Line> likelyOut,
            int keep) {
        final long t0 = forge.game.WorkClock.nanoTime();
        final ForcedWinEngine[] held = new ForcedWinEngine[1];
        final Random prev = MyRandom.getThreadRandom();
        final Object prevIds = forge.util.IdScope.capture();
        final Object prevCache = AiCache.captureScope();
        MyRandom.setThreadRandom(new PlayoutKeys.TrackedRandom(seed));
        AiCache.openScope();
        if (lim.rootIds != null) {
            forge.util.IdScope.install(cloneScope(lim.rootIds)); // sdcc-bridge-1111
        } else {
            forge.util.IdScope.open();
        }
        // review #149 S2-2: the caller's limits are restored in finally (an engine error must not leave pass state)
        final int nodeCap0 = lim.nodes;
        final boolean passTurn0 = lim.passTurn;
        try {
            final ForcedWinEngine e = new ForcedWinEngine(lim, st, deadline, seed);
            e.stepBase = st.steps;
            e.cardBase = st.cards;
            held[0] = e;
            if (DIAG != null) {
                e.diagSid = DIAG_SID.incrementAndGet();
            }
            if (likelyOut != null) {
                e.collect = new ArrayList<>();
                e.keep = Math.max(1, keep) * 3;
            }
            final Node root = new Node();
            synchronized (live) {
                final GameCopier copier = new GameCopier(live, true);
                copier.setCopyPending(GameCopier.SOLVER_COPY_PENDING); // gamecopier-fidelity-1030
                copier.setPendingStrict(true); // review #156 S2: a copy with a gap fails this node / world
                copier.setCopyFidelity(1); // storm count, per-turn records
                copyStackIf(copier, live, lim.stack); // R3-5
                copier.setTurnLimits(lim.turnLimits); // engine-reach-1107
                copier.setOffBattlefieldLimits(lim.offBattlefieldLimits); // house p12
                copier.setHistoryLki(lim.historyLki); // house p13
                copier.setCopyBackFace(lim.copyBackFace); // house p15
                copier.setCopyDungeon(lim.copyDungeon); // sdcc-copycast-1114
                copier.setStackAbilityCopies(lim.stackAbilityCopies); // house p16
                copier.setStackHistory(lim.stackHistory); // house p17
                root.g = copier.makeCopy();
                root.g.staleStatics = lim.staleStatics;
                root.g.stalePlayerStatics = lim.stalePlayerStatics;
                root.me = (Player) copier.find(liveMe);
                st.copies++;
                root.cards = cardCount(root.g);
                st.cards += root.cards;
                final Random rng = new Random(LookaheadSearch.mix(seed, 2));
                if (lim.redraw != null) {
                    lim.redraw.apply(live, liveMe, root.g, root.me, rng); // honest-belief-1020
                }
                for (Player o : root.me.getOpponents()) {
                    ForcedWinSolver.hideOrSample(live, liveMe, (Player) live.getPlayer(o.getId()), o, true, rng, lim.redraw,
                            lim.ownCanonical);
                }
                if (lim.ownKnownTop >= 0) {
                    ForcedWinSolver.shuffleUnknownOwnLibrary(root.me, lim.ownKnownTop, lim.ownPinned, rng, lim.ownCanonical);
                }
            }
            root.ids = cloneScope(forge.util.IdScope.capture());
            e.startTurn = root.g.getPhaseHandler().getTurn();
            root.turn = e.startTurn;
            if (lim.cycles) {
                root.pv = progress(root.g, root.me);
                if (lim.loopMacro) {
                    root.mk = macroKey(root.g, root.me);
                }
            }
            // this turn first (same-turn wins are preferred and cheaper); then lines that pass the turn once
            final boolean twoTurns = lim.passTurn;
            lim.passTurn = false;
            final int nodeCap = lim.nodes;
            lim.nodes = twoTurns ? nodeCap / 2 : nodeCap;
            e.passCap = lim.nodes;
            if (lim.perSearchNodes) {
                lim.nodes += st.nodes; // solver-cap12-1030: this pass's share from here, not from the solver's birth
            }
            e.passStart = st.nodes;
            if (DIAG != null) {
                diag("{\"e\":\"S\",\"row\":" + jq(ForcedWinSolver.DIAG_ROW.get()) + ",\"sid\":" + e.diagSid + ",\"turn\":" + e.startTurn
                        + ",\"rootCards\":" + root.cards + ",\"hand\":" + jq(root.me.getCardsIn(ZoneType.Hand)) + ",\"bf\":"
                        + jq(root.me.getCardsIn(ZoneType.Battlefield)) + ",\"nodesCap\":" + nodeCap + ",\"stepsCap\":"
                        + lim.totalSteps + ",\"cardsCap\":" + lim.totalCards + ",\"branching\":" + lim.branching
                        + ",\"twoTurns\":" + twoTurns + "}");
            }
            List<Step> win;
            final boolean focus = lim.focus && lim.order == null; // sdcc-order-1111
            if (focus) {
                win = e.focusSearch(root, twoTurns, nodeCap);
            } else if (lim.frontierAfterPct > 0) {
                win = e.staged(root); // engine-reach-1107
            } else {
                win = e.dfs(root, 0);
            }
            if (!focus && win == null && twoTurns && forge.game.WorkClock.nanoTime() < deadline) {
                lim.passTurn = true;
                final int scale = Math.max(1, lim.passScale); // solver-gaps-1104 (1 = unchanged)
                lim.nodes = st.nodes + nodeCap / 2 * scale;
                e.passCap = nodeCap / 2 * scale;
                e.passStart = st.nodes;
                if (lim.passBudget) {
                    e.stepBase = st.steps; // endstep-rows-1103: pass 2's own step and card budgets
                    e.cardBase = st.cards;
                    e.budgetScale = scale; // solver-gaps-1104
                }
                e.seen.clear();
                e.table.clear();
                e.diagPass = 2;
                win = e.dfs(root, 0);
            }
            lim.passTurn = twoTurns;
            lim.nodes = nodeCap;
            if (win == null && !e.alts.isEmpty()) {
                win = e.alts.get(0); // solver-gaps-1104 (engineAltLines): the budget ended with lines recorded
            }
            if (!e.alts.isEmpty()) {
                e.stoppedByCap = false; // a stop after the first line is not a cap (off never searched past it)
                e.stoppedByTime = false;
            }
            if (win == null && e.shareHit) {
                e.capAt("nodes-share", st.nodes, lim.nodes); // solver-gaps-1104: a share stop without a line is a cap
            }
            if (likelyOut != null && e.collect != null) {
                final int rootScore = e.evaluator.getStaticScore(root.g, root.me).value;
                e.collect.sort((x, y) -> Integer.compare(y.score, x.score));
                final Set<String> keys = new HashSet<>();
                for (Cand c : e.collect) {
                    if (likelyOut.size() >= keep) {
                        break;
                    }
                    if (c.score > rootScore && keys.add(c.key)) {
                        final Line l = new Line(c.path, List.of(), 0, root.me.getLife(), 0, 0, List.of(), "likely");
                        likelyOut.add(l);
                    }
                }
            }
            if (win == null) {
                return null;
            }
            final Line out = new Line(win, List.of(), win.stream().anyMatch(x -> x.pass) ? 1 : 0, root.me.getLife(), 0, 0,
                    List.of(), "engine");
            for (List<Step> alt : e.alts) {
                if (alt != win) {
                    out.alternates.add(new Line(alt, List.of(), alt.stream().anyMatch(x -> x.pass) ? 1 : 0,
                            root.me.getLife(), 0, 0, List.of(), "engine")); // solver-gaps-1104
                }
            }
            return out;
        } catch (RuntimeException | StackOverflowError ex) {
            ForcedWinSolver.receipt("FORCED_WIN engine error " + ex);
            return null;
        } finally {
            lim.nodes = nodeCap0;
            lim.passTurn = passTurn0;
            st.nanos += forge.game.WorkClock.nanoTime() - t0;
            if (DIAG != null && held[0] != null) {
                final ForcedWinEngine e = held[0];
                diag("{\"e\":\"E\",\"sid\":" + e.diagSid + ",\"cap\":" + jq(e.capWhy) + ",\"time\":" + e.stoppedByTime
                        + ",\"life\":" + e.stoppedByLifetime + ",\"steps\":" + (st.steps - e.stepBase) + ",\"cards\":"
                        + (st.cards - e.cardBase) + ",\"pass\":" + e.diagPass + ",\"ms\":" + (forge.game.WorkClock.nanoTime() - t0) / 1_000_000 + "}");
            }
            if (held[0] != null) {
                // bvw-step1-build-1024 (diagnostics): which budget stopped this search, if any
                if (held[0].stoppedByCap) {
                    st.capStops++;
                    st.capEvents.add(new Object[] {held[0].capWhy == null ? "?" : held[0].capWhy, held[0].capValue,
                            held[0].capLimit});
                } else if (held[0].stoppedByTime) {
                    st.deadlineStops++;
                }
                if (held[0].stoppedByLifetime) {
                    st.lifetimeStops++;
                }
            }
            AiCache.installScope(prevCache);
            forge.util.IdScope.install(prevIds);
            MyRandom.setThreadRandom(prev);
        }
    }

    /** bvw-step1-build-1024: the cards in a game (every player's zones and the stack): a copy's size. */
    static int cardCount(Game g) {
        int n = g.getStack().size();
        for (Player p : g.getPlayers()) {
            for (ZoneType z : COUNTED_ZONES) {
                n += p.getCardsIn(z).size();
            }
        }
        return n;
    }

    private static final ZoneType[] COUNTED_ZONES = {ZoneType.Hand, ZoneType.Library, ZoneType.Graveyard,
            ZoneType.Battlefield, ZoneType.Exile, ZoneType.Command};

    /**
     * R3-5 (engineStack only; {@code on} false = nothing changes): copy the source game's stack too when it holds items
     * GameCopier can copy faithfully (a response's root, worlds and nodes).
     */
    static void copyStackIf(GameCopier copier, Game src, boolean on) {
        if (on && !src.getStack().isEmpty() && GameCopier.stackUnsupported(src) == null) {
            copier.setCopyStack(true);
        }
    }

    static Object cloneScope(Object captured) {
        if (!(captured instanceof AtomicInteger[] a)) {
            return captured;
        }
        final AtomicInteger[] b = new AtomicInteger[a.length];
        for (int i = 0; i < a.length; i++) {
            b[i] = new AtomicInteger(a[i].get());
        }
        return b;
    }

    /** engine-reach-1107: a stage's own end (WorkClock.nanoTime(); 0 = none), inside the search's deadline. */
    private long stageEnd;

    private boolean out() {
        if (st.nodes >= shareNodes || st.steps - stepBase >= shareSteps) {
            shareHit = true; // solver-gaps-1104: this root pass move's share is spent (not the search's budget)
            return true;
        }
        if (st.nodes >= lim.nodes) {
            if (st.nodes - passStart < passCap) {
                stoppedByLifetime = true; // review #10: the cap was reached with earlier searches' nodes
            } else {
                capAt("nodes", st.nodes, lim.nodes);
            }
            return true;
        }
        if (lim.totalSteps > 0 && st.steps - stepBase >= (long) lim.totalSteps * budgetScale) {
            capAt("steps", st.steps - stepBase, (long) lim.totalSteps * budgetScale); // bvw-step1-build-1024: step cap
            return true;
        }
        if (lim.totalCards > 0 && st.cards - cardBase >= lim.totalCards * budgetScale) {
            capAt("cards", st.cards - cardBase, lim.totalCards * budgetScale); // bvw-step1-build-1024: copied-card cap
            return true;
        }
        if (forge.game.WorkClock.nanoTime() > deadline) {
            stoppedByTime = true;
            return true;
        }
        if (stageEnd != 0 && forge.game.WorkClock.nanoTime() > stageEnd) {
            return true; // engine-reach-1107: a stage of the search ends (engineFrontierPct)
        }
        if (forge.ai.AiWork.spent()) {
            capAt("aiWork", 0, 0); // rollout-budget-1101: the decision's Forge AI work cap (no budget open = never here)
            return true;
        }
        return false;
    }

    private void diagNode(Node node, int depth, List<Step> moves) {
        if (DIAG == null) {
            return;
        }
        final StringBuilder b = new StringBuilder();
        for (Step m : moves) {
            b.append(m).append(" ;; ");
        }
        diag("{\"e\":\"N\",\"sid\":" + diagSid + ",\"aid\":" + node.diagAid + ",\"d\":" + depth + ",\"pass\":" + diagPass
                + ",\"passed\":" + node.passed + ",\"n\":" + moves.size() + ",\"steps\":" + (st.steps - stepBase)
                + ",\"moves\":" + jq(b) + "}");
    }

    /** engine-reach-1107 ({@link Limits#frontierAfterPct}): depth-first for its share of the time left, then the frontier. */
    private List<Step> staged(Node root) {
        final long t = forge.game.WorkClock.nanoTime();
        stageEnd = t + (deadline - t) / 100 * lim.frontierAfterPct;
        List<Step> win = null;
        try {
            win = dfs(root, 0);
            stageEnd = 0;
            if (win == null && forge.game.WorkClock.nanoTime() < deadline) {
                table.clear();
                seen.clear();
                win = frontier(root);
            }
        } finally {
            stageEnd = 0;
        }
        return win;
    }

    /** A state's delta value: what a line still has to work with, and what it has done. Search order only. */
    private double delta(Node n, Node parent) {
        final long[] v = progress(n.g, n.me);
        double s = v[0] + 0.25 * v[1] + v[2] * 0.25 + 2 * v[3] + v[4] + v[5] + v[7] + 2 * v[8];
        for (Card c : n.me.getCardsIn(ZoneType.Battlefield)) {
            if (!c.isTapped() && !c.getManaAbilities().isEmpty()) {
                s += 1;
            } else if (!c.isLand() && c.getManaAbilities().isEmpty()) {
                s += 1;
            }
        }
        if (parent != null && n.me.getCardsIn(ZoneType.Library).size() < parent.me.getCardsIn(ZoneType.Library).size()) {
            s -= 1; // a line that needs no luck first
        }
        return s - 0.25 * n.path.size();
    }

    private List<Step> frontier(Node root) {
        final java.util.PriorityQueue<Node> best = new java.util.PriorityQueue<>((a, b) -> Double.compare(b.score, a.score));
        final java.util.ArrayDeque<Node> old = new java.util.ArrayDeque<>();
        root.score = 0;
        root.taken = false;
        best.add(root);
        old.add(root);
        int pick = 0;
        while (!out()) {
            final java.util.Queue<Node> q = pick++ % 2 == 0 ? best : old;
            Node n = q.poll();
            while (n != null && n.taken) {
                n = q.poll();
            }
            if (n == null) {
                if (best.isEmpty() && old.isEmpty()) {
                    return null;
                }
                continue;
            }
            n.taken = true;
            final List<Node> kids = new ArrayList<>();
            final List<Step> win = expand(n, kids, 0);
            if (win != null) {
                return win;
            }
            best.addAll(kids);
            old.addAll(kids);
            while (best.size() > lim.frontierMax) {
                final Node worst = java.util.Collections.min(best, (a, b) -> Double.compare(a.score, b.score));
                best.remove(worst);
                worst.taken = true;
            }
        }
        return null;
    }

    /** One node of the frontier: its moves, as {@link #dfs} plays them, the children queued. A win (verified) is returned. */
    private List<Step> expand(Node node, List<Node> kids, int depth) {
        st.nodes++;
        forge.util.IdScope.install(cloneScope(node.ids));
        LookaheadSearch.givePriority(node.g.getPhaseHandler(), node.me);
        final List<Step> moves = moves(node);
        if (outletSkip != null) {
            final Set<String> skip = outletSkip;
            outletSkip = null; // first ply only
            moves.removeIf(m -> skip.contains(m.kind + "|" + m.hostId + "|" + m.desc));
        }
        if (TRACE) {
            ForcedWinSolver.receipt("FW_ENGINE frontier score=" + node.score + " path=" + node.path + " moves=" + moves);
        }
        int tried = 0;
        final Set<Step> variants = new HashSet<>();
        for (int mi = 0; mi < moves.size(); mi++) {
            final Step mv = moves.get(mi);
            if (out()) {
                break;
            }
            if (!variants.contains(mv) && tried >= lim.branching) {
                continue;
            }
            if (!variants.contains(mv)) {
                tried++;
            }
            st.moves++;
            final Applied a = apply(node, mv);
            if (a == null) {
                continue;
            }
            if (mv.pickName == null && !a.pickCandidates.isEmpty()) {
                int k = 0;
                for (String name : a.pickCandidates) {
                    if (k++ >= lim.targetVariants) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.pickName = name;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            if (mv.triggerRef == null && !a.triggerCandidates.isEmpty()) {
                int k = 0;
                for (String ref : a.triggerCandidates) {
                    if (k++ >= (lim.triggerTargets ? lim.triggerVariants : lim.targetVariants)) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.triggerRef = ref;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            creditVariants(mv, a, moves, mi + 1, variants); // sdcc-loops-1111 (off: nothing)
            if (a.won) {
                final List<Step> path = new ArrayList<>(node.path);
                path.add(mv);
                if (lim.verify == null || lim.verify.test(path)) {
                    return path;
                }
                st.refutedWins++;
                forge.util.IdScope.install(cloneScope(node.ids));
                continue;
            }
            if (a.child == null) {
                continue;
            }
            a.child.path.addAll(node.path);
            a.child.path.add(mv);
            a.child.passed = node.passed || mv.pass && !mv.toEnd; // solver-gaps-1104: PASS_END rests before our turn
            a.child.parent = node;
            a.child.pv = progress(a.child.g, a.child.me);
            List<Step> body = loopBody(a.child, lim.longLoops);
            int played = 2;
            if (body == null && lim.longLoops) {
                body = cycleBody(a.child);
                played = 1;
            }
            if (body == null && lim.looseCycles) {
                body = looseCycleBody(a.child);
                played = 1;
            }
            Node next = a.child;
            if (body != null && inOutlet) {
                st.pruned++;
                continue;
            }
            if (body != null) {
                final Forward fw = fastForward(a.child, body, played);
                if (fw.win != null) {
                    if (lim.verify == null || lim.verify.test(fw.win)) {
                        return fw.win;
                    }
                    st.refutedWins++;
                    forge.util.IdScope.install(cloneScope(node.ids));
                }
                next = fw.node;
                if (next == null) {
                    continue;
                }
            }
            if (seenDominated(next)) {
                st.pruned++;
                continue;
            }
            next.score = delta(next, node) + (body != null ? 1000 : 0);
            kids.add(next);
        }
        return null;
    }

    private List<Step> dfs(Node node, int depth) {
        if (lim.pathCards > 0 && pathCards + node.cards > lim.pathCards) {
            st.pathPrunes++; // bvw-step1-build-1024: budget=counter's memory guard (0 = off: never here)
            return null;
        }
        pathCards += node.cards;
        st.peakLive = Math.max(st.peakLive, pathCards);
        try {
            return dfs0(node, depth);
        } finally {
            pathCards -= node.cards;
        }
    }

    private List<Step> dfs0(Node node, int depth) {
        if (lim.order != null) {
            return dfs0Ordered(node, depth); // R3-3
        }
        if (lim.focus) {
            return dfs0Focus(node, depth); // sdcc-order-1111
        }
        if (out() || depth >= lim.depth) {
            return null;
        }
        st.nodes++;
        forge.game.WorkClock.tick(forge.game.WorkClock.Site.ENGINE_NODE); // work-units-1107 (no clock = no-op)
        forge.util.IdScope.install(cloneScope(node.ids));
        // a node is our priority with an empty stack (the copy was taken just after we passed it)
        LookaheadSearch.givePriority(node.g.getPhaseHandler(), node.me);
        final List<Step> moves = moves(node);
        diagNode(node, depth, moves);
        if (outletSkip != null) {
            final Set<String> skip = outletSkip;
            outletSkip = null; // first ply only
            moves.removeIf(m -> skip.contains(m.kind + "|" + m.hostId + "|" + m.desc));
        }
        if (sinkPly) {
            sinkPly = false; // sdcc-loops-1111: first ply only
            moves.removeIf(m -> m.xValue <= 0);
        }
        if (passPly) {
            passPly = false; // sdcc-loops-1111: first ply only
            moves.removeIf(m -> !m.pass || m.toEnd);
        }
        if (attackPly) {
            attackPly = false; // sdcc-integ2-1111: first ply only
            moves.removeIf(m -> m.kind != AbilKind.ATTACK);
        }
        if (TRACE) {
            ForcedWinSolver.receipt("FW_ENGINE node depth=" + depth + " path=" + node.path + " moves=" + moves);
        }
        int tried = 0;
        final Set<Step> variants = new HashSet<>();
        final Set<Step> deferred = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()); // sdcc-loops-1111
        final Set<Step> closeLed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()); // sdcc-loopclose-1119
        // labeller-v2 (a)/(e): variants applied while ranking, kept for their turn in the loop (by identity)
        final java.util.Map<Step, Applied> pre = new java.util.IdentityHashMap<>();
        final List<Applied> luck = lim.verify != null ? new ArrayList<>() : null; // unified-search-1106
        final int libHere = node.me.getCardsIn(ZoneType.Library).size();
        for (int mi = 0; mi < moves.size(); mi++) {
            final Step mv = moves.get(mi);
            // solver-gaps-1015: the branching cap counts distinct moves only; the forced-answer variants of a move (its
            // picks, its trigger targets) have their own cap and no longer crowd the other moves out (Natural Order's
            // variants used every branch, so casting Llanowar Elves first was never tried)
            // R3-4 (a): an X variant (xValue >= 0, engineX only) is a variant of its move, like a forced pick
            final boolean variant = variants.contains(mv) || mv.xValue >= 0 || deferred.contains(mv);
            if (out() || !variant && tried >= lim.branching) {
                if (out()) {
                    break;
                }
                continue;
            }
            if (!variant) {
                tried++;
            }
            final Applied a;
            if (pre.containsKey(mv)) {
                a = pre.remove(mv);
            } else {
                st.moves++;
                a = apply(node, mv);
            }
            if (TRACE) {
                ForcedWinSolver.receipt("FW_ENGINE   move " + mv + " -> " + (a == null ? "error " + lastError
                        : a.won ? "WON" : a.child == null ? "no-rest(" + a.why + ")" : "rest"));
            }
            if (a == null) {
                continue;
            }
            final boolean again = deferred.contains(mv);
            if (lim.loopCredit && !again && !a.won && a.declined && a.rec == null && !mv.pass && mv.kind != AbilKind.ATTACK
                    && mv.kind != AbilKind.REPEAT && !TriggerTargets.saysYes(mv.triggerRef)) {
                // sdcc-loops-1111: Forge AI declined an optional trigger of ours: the "yes" variant is searched first, this
                // move (already applied) right after it
                final Step v = mv.copy();
                v.triggerRef = mv.triggerRef == null ? "Y" : "Y>" + mv.triggerRef;
                moves.add(mi + 1, v);
                variants.add(v);
                moves.add(mi + 2, mv);
                pre.put(mv, a);
                deferred.add(mv);
                continue;
            }
            if (closeLead(mv, a, closeLed)) {
                // sdcc-loopclose-1119 (loopCloseFirst; off: false): the variant aimed at the move's own host is searched
                // first, this move (already applied) right after it; its other variants follow it as before
                final Step v = mv.copy();
                v.triggerRef = a.closeRef;
                moves.add(mi + 1, v);
                variants.add(v);
                moves.add(mi + 2, mv);
                pre.put(mv, a);
                deferred.add(mv);
                continue;
            }
            if (a.rec != null) {
                if (a.rec.miss && !a.won) {
                    continue; // a forced answer that did not apply: the same play as another variant
                }
                mv.cacPlayed = new ArrayList<>(a.rec.played);
            }
            if (!a.won && (a.rec != null || lim.pay)) {
                int at = mi + 1;
                if (a.rec != null) {
                    at = expandCac(node, mv, a.rec, moves, at, variants, pre);
                }
                if (lim.pay && mv.payFloats == null && (mv.cac == null || mv.cac.isEmpty())) {
                    expandPay(node, mv, a, moves, at, variants, pre);
                }
            }
            if (again) {
                a.declined = false; // its "yes" variant is already in the list
            }
            if (mv.pickName == null && !a.pickCandidates.isEmpty()) {
                // the move searched our library: try it again with each of a few forced picks next (biggest first)
                int k = 0;
                for (String name : a.pickCandidates) {
                    if (k++ >= lim.targetVariants) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.pickName = name;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            if (mv.triggerRef == null && !a.triggerCandidates.isEmpty()) {
                // the move caused a targeting trigger of ours: try it again with each of a few forced targets next
                final String led = closeLed.contains(mv) ? a.closeRef : null; // sdcc-loopclose-1119: searched already
                int k = 0, at = 0;
                for (String ref : a.triggerCandidates) {
                    if (k++ >= (lim.triggerTargets ? lim.triggerVariants : lim.targetVariants)) {
                        break;
                    }
                    if (ref.equals(led)) {
                        continue;
                    }
                    final Step v = mv.copy();
                    v.triggerRef = ref;
                    moves.add(mi + ++at, v);
                    variants.add(v);
                }
            }
            creditVariants(mv, a, moves, mi + 1, variants); // sdcc-loops-1111 (off: nothing)
            if (a.won) {
                final List<Step> path = new ArrayList<>(node.path);
                path.add(mv);
                final List<Step> w = wonVerified(path, node); // solver-gaps-1104 (altLines), unified-search-1106 (verify)
                if (w != null) {
                    return w;
                }
                continue;
            }
            if (collect != null && a.child != null && !node.passed && !mv.pass && a.child.turn == startTurn) {
                // Part B: a this-turn position, valued statically
                try {
                    final int score = evaluator.getStaticScore(a.child.g, a.child.me).value;
                    final List<Step> path = new ArrayList<>(node.path);
                    path.add(mv);
                    collect.add(new Cand(path, score, a.key));
                    if (collect.size() > 4 * keep) {
                        collect.sort((x, y) -> Integer.compare(y.score, x.score));
                        collect.subList(keep, collect.size()).clear();
                    }
                } catch (RuntimeException ex) {
                    // no value
                }
            }
            if (a.child == null) {
                continue;
            }
            final List<Step> r = descendShared(node, mv, a, depth, luck, libHere);
            if (r != null) {
                return r;
            }
        }
        if (luck != null) {
            for (Applied a : luck) {
                if (out()) {
                    break;
                }
                final List<Step> r = dfs(a.child, depth + 1);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ sdcc-order-1111: engineFocus

    /** What {@link #focusGain} compares between a node and the node a move leads to. */
    static final class FocusSig {
        long[] pv;
        final java.util.Map<String, Integer> bf = new java.util.HashMap<>(), untapped = new java.util.HashMap<>();
        final Set<Integer> untappedIds = new HashSet<>(), offLibrary = new HashSet<>(), hand = new HashSet<>();
        final Set<Integer> onBattlefield = new HashSet<>();
        /** Our attached permanents: card id -> what it is attached to (a card's id, or -1 - a player's id). */
        final java.util.Map<Integer, Integer> attached = new java.util.HashMap<>();
        int mana, library, oppCreatures;
        /** The abilities we can play and pay for (card name and text; targets not checked); filled when first asked. */
        Set<String> playable;
    }

    /** This search's move classes: {times applied, times productive}. */
    private final java.util.Map<String, int[]> focusSeen = new java.util.HashMap<>();
    /** The class of each step of this search (for the winning line's classes). */
    private final java.util.Map<Step, String> focusClassOf = new java.util.IdentityHashMap<>();
    /** Set when the current repetition left a move out for the allowance (so a larger allowance has more to search). */
    private boolean focusCut;

    private int focusLeft(Node n) {
        Node x = n;
        while (x != null && x.focusLeft < 0) {
            x = x.parent;
        }
        return x == null ? 0 : x.focusLeft;
    }

    /**
     * engineFocus: the search, repeated with an allowance of 0, 1, 2, ... per line (an unproductive mana float spends 1
     * of it, any other unproductive move 2); each repetition
     * searches this turn and then (twoTurns) the lines that pass the turn once. The passes share the search's nodes. It
     * ends at a win, at the budget, or when a repetition left no move out.
     */
    private List<Step> focusSearch(Node root, boolean twoTurns, int nodeCap) {
        lim.nodes = lim.perSearchNodes ? st.nodes + nodeCap : nodeCap;
        passCap = nodeCap;
        passStart = st.nodes;
        List<Step> win = null;
        long turnNanos = 0; // the time this turn's searches took so far
        for (int d = 0; d <= lim.depth && win == null; d++) {
            st.focusDepth = Math.max(st.focusDepth, d);
            focusCut = false;
            for (int pass = 0; pass < (twoTurns ? 2 : 1) && win == null && !out(); pass++) {
                lim.passTurn = pass == 1;
                diagPass = pass + 1;
                seen.clear();
                table.clear();
                root.focusLeft = d;
                final long t0 = forge.game.WorkClock.nanoTime();
                if (pass == 1 && deadline != Long.MAX_VALUE) {
                    // the lines across the turn leave time for this turn's lines at the next allowances: four times
                    // what this turn's searches took so far, at most half of what is left (a turn's search that was
                    // cheap leaves them nearly all of it); a share that ends is not an exhausted search
                    final long rest = Math.max(0L, deadline - t0);
                    stageEnd = t0 + rest - Math.min(rest / 2, 4 * turnNanos);
                }
                try {
                    win = dfs(root, 0);
                    if (stageEnd != 0 && forge.game.WorkClock.nanoTime() > stageEnd) {
                        focusCut = true;
                    }
                } finally {
                    stageEnd = 0;
                    if (pass == 0) {
                        turnNanos += forge.game.WorkClock.nanoTime() - t0;
                    }
                }
            }
            if (!focusCut || out()) {
                break;
            }
        }
        if (win != null && lim.focusKillers != null) {
            for (Step x : win) {
                final String c = focusClassOf.get(x);
                if (c != null) {
                    lim.focusKillers.add(c);
                }
                if (x.body != null) {
                    for (Step b : x.body) {
                        final String cb = focusClassOf.get(b);
                        if (cb != null) {
                            lim.focusKillers.add(cb);
                        }
                    }
                }
            }
        }
        return win;
    }

    /**
     * A move's class: its kind, card name, ability text and colour, the state of its card, and its targets by name and
     * state (ids left out). The same ability in another state of its card or target is another class: what it did
     * untapped says nothing about what it does once the target is tapped or new.
     */
    private String focusClass(Node node, Step mv) {
        if (mv.pass) {
            return mv.toEnd ? "PASS_END" : "PASS";
        }
        if (mv.kind == AbilKind.ATTACK) {
            return "ATTACK";
        }
        final StringBuilder sb = new StringBuilder(96);
        sb.append(mv.kind).append('|').append(mv.hostName).append('|').append(mv.desc).append('|').append(mv.floatColor);
        try {
            sb.append('|').append(focusCardState(node.g.findById(mv.hostId), node.me));
            for (String ref : mv.targetRefs) {
                final int at = ref.indexOf(':');
                final String r = at < 0 ? ref : ref.substring(at + 1);
                final int id = Integer.parseInt(r.substring(1));
                if (r.charAt(0) == 'C') {
                    final Card c = node.g.findById(id);
                    sb.append('|').append(c == null ? "?" : c.getName()).append(focusCardState(c, node.me));
                } else {
                    sb.append('|').append(id == node.me.getId() ? "me" : "opp");
                }
            }
        } catch (RuntimeException e) {
            sb.append("|?").append(mv.targetRefs);
        }
        return sb.toString();
    }

    /** A card's state as far as two cards of one name can differ for a move: zone, controller, tapped, sick, counters, size, attachments. */
    private static String focusCardState(Card c, Player me) {
        if (c == null) {
            return "?";
        }
        final forge.game.zone.Zone z = c.getZone();
        final StringBuilder sb = new StringBuilder(32);
        sb.append(z == null ? "-" : z.getZoneType().toString()).append(c.getController() == me ? 'm' : 'o');
        if (c.isInPlay()) {
            sb.append(c.isTapped() ? 'T' : 'U').append(c.isSick() ? 's' : '-').append(c.getCounters());
            if (c.isCreature()) {
                sb.append(c.getNetPower()).append('/').append(c.getNetToughness()).append('d').append(c.getDamage());
            }
            sb.append(c.getEntityAttachedTo() == null ? "" : "@" + c.getEntityAttachedTo().getName());
            for (Card at : c.getAttachedCards()) {
                sb.append('+').append(at.getName());
            }
        }
        return sb.toString();
    }

    /** The move's class with its cost and forced answers: equal keys at one node are the same move of interchangeable cards. */
    private String focusTwinKey(Node node, Step mv, String cls) {
        return cls + '#' + mv.costKey + '#' + mv.xValue + '#' + mv.triggerRef + '#' + mv.pickName + '#' + mv.cac + '#'
                + mv.payFloats;
    }

    /** 0 killers (classes of earlier winning lines), 1 the engine's own order, 2 classes seen unproductive only. */
    private int focusRank(Step mv, String cls, boolean first) {
        if (mv.pass || mv.kind == AbilKind.ATTACK) {
            return first ? -1 : 1;
        }
        if (lim.focusKillers != null && lim.focusKillers.contains(cls)) {
            return 0;
        }
        final int[] h = focusSeen.get(cls);
        return h == null || h[1] > 0 ? 1 : 2;
    }

    /** What an unproductive move spends of a line's allowance: a mana float 1, any other move 2. */
    private static int focusPrice(Step mv) {
        return mv.kind == AbilKind.FLOAT ? 1 : 2;
    }

    private FocusSig focusSig(Node n) {
        if (n.fsig != null) {
            return n.fsig;
        }
        final FocusSig s = new FocusSig();
        s.pv = progress(n.g, n.me);
        for (Card c : n.me.getCardsIn(ZoneType.Battlefield)) {
            s.bf.merge(c.getName(), 1, Integer::sum);
            s.offLibrary.add(c.getId());
            s.onBattlefield.add(c.getId());
            final forge.game.GameEntity on = c.getEntityAttachedTo();
            if (on != null) {
                s.attached.put(c.getId(), on instanceof Card ? on.getId() : -1 - on.getId());
            }
            if (!c.isTapped()) {
                s.untapped.merge(c.getName(), 1, Integer::sum);
                s.untappedIds.add(c.getId());
                if (!c.getManaAbilities().isEmpty()) {
                    s.mana++;
                }
            }
        }
        for (ZoneType z : new ZoneType[] {ZoneType.Graveyard, ZoneType.Exile}) {
            for (Card c : n.me.getCardsIn(z)) {
                s.offLibrary.add(c.getId());
            }
        }
        for (Card c : n.me.getCardsIn(ZoneType.Hand)) {
            s.hand.add(c.getId());
        }
        s.mana += n.me.getManaPool().totalMana();
        s.library = n.me.getCardsIn(ZoneType.Library).size();
        for (Player o : n.me.getOpponents()) {
            s.oppCreatures += o.getCreaturesInPlay().size();
        }
        n.fsig = s;
        return s;
    }

    private Set<String> focusPlayable(Node n) {
        final FocusSig s = focusSig(n);
        if (s.playable != null) {
            return s.playable;
        }
        final Set<String> out = new HashSet<>();
        final Object prev = forge.util.IdScope.capture();
        try {
            forge.util.IdScope.install(cloneScope(n.ids));
            LookaheadSearch.givePriority(n.g.getPhaseHandler(), n.me);
            for (ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile,
                    ZoneType.Command}) {
                for (Card c : n.me.getCardsIn(z)) {
                    final List<SpellAbility> all;
                    try {
                        all = c.getAllPossibleAbilities(n.me, true);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    for (SpellAbility sa0 : all) {
                        if (sa0.isManaAbility()) {
                            continue;
                        }
                        final String key = sa0.isLandAbility() ? "LAND|" + c.getName() : c.getName() + "|" + sa0.getDescription();
                        if (out.contains(key)) {
                            continue;
                        }
                        if (sa0.isLandAbility()) {
                            out.add(key);
                            continue;
                        }
                        final SpellAbility sa = ForcedWinProbe.countedCopy(sa0, n.me);
                        sa.setActivatingPlayer(n.me);
                        if (sa.canPlay() && ComputerUtilCost.canPayCost(sa, n.me, false)) {
                            out.add(key);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // what was read stands
        } finally {
            forge.util.IdScope.install(prev);
        }
        s.playable = out;
        return out;
    }

    /**
     * engineFocus: whether the move from {@code node} to {@code a.child} did something for us that the engine can read
     * (see {@link Limits#focus}); null = not productive, else the reason. Also notes the permanents it untapped or made.
     */
    private String focusGain(Node node, Step mv, Applied a) {
        final FocusSig ns = focusSig(node), cs = focusSig(a.child);
        // the mana sources made or untapped on this line and not floated since: floating one again is a loop's step
        final Set<Integer> fresh = new HashSet<>();
        if (!mv.pass) {
            if (node.fresh != null) {
                fresh.addAll(node.fresh);
            }
            for (Integer id : cs.untappedIds) {
                if (!ns.untappedIds.contains(id)) {
                    fresh.add(id);
                }
            }
            if (mv.kind == AbilKind.FLOAT) {
                fresh.remove(mv.hostId);
            }
            fresh.retainAll(cs.untappedIds);
        }
        a.child.fresh = fresh;
        if (mv.pass) {
            return "pass";
        }
        for (int i = 0; i < PROGRESS; i++) {
            // the storm count (5) only when nothing was drawn: a spell that only draws is not progress by being cast
            if (cs.pv[i] > ns.pv[i] && (i != 5 || cs.library >= ns.library)) {
                return "progress" + i;
            }
        }
        if (cs.oppCreatures < ns.oppCreatures) {
            return "oppCreature";
        }
        for (java.util.Map.Entry<String, Integer> e : cs.bf.entrySet()) {
            if (e.getValue() > ns.bf.getOrDefault(e.getKey(), 0)) {
                return "permanent";
            }
        }
        if (a.pickLibrary) {
            return "search";
        }
        for (java.util.Map.Entry<String, Integer> e : cs.untapped.entrySet()) {
            if (e.getValue() > ns.untapped.getOrDefault(e.getKey(), 0)) {
                return "untap";
            }
        }
        if (cs.mana > ns.mana) {
            return "mana";
        }
        for (java.util.Map.Entry<Integer, Integer> e : cs.attached.entrySet()) {
            // a permanent of ours that was on the battlefield is now attached to something else (an Equipment moved):
            // what its old and new bearer can do changed; the table stops a line that only moves it back and forth
            if (ns.onBattlefield.contains(e.getKey()) && !e.getValue().equals(ns.attached.get(e.getKey()))) {
                return "attached";
            }
        }
        if (mv.kind == AbilKind.FLOAT && node.fresh != null && node.fresh.contains(mv.hostId)) {
            return "floatFresh";
        }
        for (Integer id : cs.hand) {
            if (ns.offLibrary.contains(id)) {
                return "returned";
            }
        }
        if (cs.library >= ns.library) {
            // not after a draw: what a card from the unknown library makes playable is luck's
            final Set<String> before = focusPlayable(node);
            for (String k : focusPlayable(a.child)) {
                if (!before.contains(k)) {
                    return "enables";
                }
            }
        }
        return null;
    }

    /** The attacks this search declared without winning, by {@link #focusCombatKey}. */
    private final Set<String> focusAttacks = new HashSet<>();

    /** A combat as far as its result goes: our creatures that can attack and theirs, with their state, life and poison. */
    private static String focusCombatKey(Node n) {
        final List<String> xs = new ArrayList<>();
        final StringBuilder sb = new StringBuilder(128);
        for (Player o : n.me.getOpponents()) {
            sb.append(o.getLife()).append('/').append(o.getPoisonCounters()).append(';');
            for (Card c : o.getCardsIn(ZoneType.Battlefield)) {
                if (c.isCreature() || c.isPlaneswalker()) {
                    xs.add("o" + c.getName() + focusCardState(c, n.me));
                }
            }
        }
        for (Card c : n.me.getCreaturesInPlay()) {
            if (!c.isTapped() && !c.isSick()) {
                xs.add("m" + c.getName() + focusCardState(c, n.me));
            }
        }
        java.util.Collections.sort(xs);
        return sb.append(xs).toString();
    }

    /**
     * engineFocus: as {@link #dfs0}, with the node's allowance for unproductive moves ({@link Node#focusLeft}): a move
     * whose class this search has seen only unproductive is not applied when the allowance does not cover it; an applied
     * move that proves unproductive spends its price (and is not followed when that is more than is left). Moves are
     * tried killers first, then in the engine's order, classes seen only unproductive last; the branching cap counts
     * followed moves. Draws are not set apart (they spend the allowance).
     */
    private List<Step> dfs0Focus(Node node, int depth) {
        if (out() || depth >= lim.depth) {
            return null;
        }
        st.nodes++;
        forge.game.WorkClock.tick(forge.game.WorkClock.Site.ENGINE_NODE); // work-units-1107 (no clock = no-op)
        forge.util.IdScope.install(cloneScope(node.ids));
        LookaheadSearch.givePriority(node.g.getPhaseHandler(), node.me);
        final List<Step> moves = moves(node);
        diagNode(node, depth, moves);
        if (outletSkip != null) {
            final Set<String> skip = outletSkip;
            outletSkip = null; // first ply only
            moves.removeIf(m -> skip.contains(m.kind + "|" + m.hostId + "|" + m.desc));
        }
        // sdcc-integ2-1111 (engineFocus + engineLoopCredit): the loop outlets' first plies, as in dfs0
        if (sinkPly) {
            sinkPly = false; // first ply only
            moves.removeIf(m -> m.xValue <= 0);
        }
        if (passPly) {
            passPly = false; // first ply only
            moves.removeIf(m -> !m.pass || m.toEnd);
        }
        if (attackPly) {
            attackPly = false; // first ply only
            moves.removeIf(m -> m.kind != AbilKind.ATTACK);
        }
        final int left = focusLeft(node);
        node.focusLeft = left;
        final java.util.Map<Step, String> cls = new java.util.IdentityHashMap<>();
        final java.util.Map<Step, Integer> rank = new java.util.IdentityHashMap<>();
        final Set<String> twins = new HashSet<>();
        for (int i = 0; i < moves.size(); i++) {
            final Step m = moves.get(i);
            final String c = focusClass(node, m);
            if (!m.pass && m.kind != AbilKind.ATTACK && !twins.add(focusTwinKey(node, m, c))) {
                moves.remove(i--); // the same move of an interchangeable card (or at one): once
                continue;
            }
            cls.put(m, c);
            rank.put(m, focusRank(m, c, i == 0));
        }
        moves.sort((x, y) -> Integer.compare(rank.get(x), rank.get(y))); // stable: the engine's order within a rank
        if (TRACE) {
            ForcedWinSolver.receipt("FW_ENGINE node(focus) depth=" + depth + " left=" + left + " pass=" + lim.passTurn
                    + " path=" + node.path + " moves=" + moves);
        }
        int tried = 0;
        final Set<Step> variants = new HashSet<>();
        final java.util.Map<Step, Applied> pre = new java.util.IdentityHashMap<>();
        // sdcc-integ2-1111: a move waiting behind its "yes" variant (engineLoopCredit; empty with that key off)
        final Set<Step> deferred = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        final Set<Step> closeLed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()); // sdcc-loopclose-1119
        for (int mi = 0; mi < moves.size(); mi++) {
            final Step mv = moves.get(mi);
            if (out()) {
                break;
            }
            final boolean variant = variants.contains(mv) || mv.xValue >= 0 || deferred.contains(mv);
            String c = cls.get(mv);
            if (c == null) {
                c = focusClass(node, mv); // a variant added below
            }
            final boolean fixed = mv.pass || mv.kind == AbilKind.ATTACK;
            // this turn's search: an attack that does not win leaves only the second main phase (1 of the allowance); the
            // same combat is not declared again where that is not covered
            final boolean attackOnly = mv.kind == AbilKind.ATTACK && !lim.passTurn && !node.passed;
            String combat = null;
            if (attackOnly && left < 1) {
                try {
                    combat = focusCombatKey(node);
                } catch (RuntimeException ex) {
                    combat = null;
                }
                if (combat != null && focusAttacks.contains(combat)) {
                    focusCut = true;
                    st.focusSkips++;
                    continue;
                }
            }
            if (!variant && !fixed && left < focusPrice(mv) && !pre.containsKey(mv)) {
                final int[] h = focusSeen.get(c);
                if (h != null && h[1] == 0) {
                    focusCut = true; // seen only unproductive, and no allowance left: not applied
                    st.focusSkips++;
                    continue;
                }
            }
            if (!variant && tried >= lim.branching) {
                continue;
            }
            final Applied a;
            if (pre.containsKey(mv)) {
                a = pre.remove(mv);
            } else {
                st.moves++;
                a = apply(node, mv);
            }
            if (TRACE) {
                ForcedWinSolver.receipt("FW_ENGINE   move " + mv + " -> " + (a == null ? "error " + lastError
                        : a.won ? "WON" : a.child == null ? "no-rest(" + a.why + ")" : "rest"));
            }
            if (a == null) {
                continue;
            }
            final boolean again = deferred.contains(mv);
            if (lim.loopCredit && !again && !a.won && a.declined && a.rec == null && !fixed
                    && mv.kind != AbilKind.REPEAT && !TriggerTargets.saysYes(mv.triggerRef)) {
                // sdcc-integ2-1111 (as dfs0 under engineLoopCredit): Forge AI declined an optional trigger of ours: the
                // "yes" variant is searched first, this move (already applied) right after it. Both are of one class, so
                // the class counts as productive when either answer is.
                final Step v = mv.copy();
                v.triggerRef = mv.triggerRef == null ? "Y" : "Y>" + mv.triggerRef;
                moves.add(mi + 1, v);
                variants.add(v);
                moves.add(mi + 2, mv);
                pre.put(mv, a);
                deferred.add(mv);
                continue;
            }
            if (closeLead(mv, a, closeLed)) {
                // sdcc-loopclose-1119 (loopCloseFirst; off: false): the variant aimed at the move's own host is searched
                // first, this move (already applied) right after it; its other variants follow it as before
                final Step v = mv.copy();
                v.triggerRef = a.closeRef;
                moves.add(mi + 1, v);
                variants.add(v);
                moves.add(mi + 2, mv);
                pre.put(mv, a);
                deferred.add(mv);
                continue;
            }
            if (again) {
                a.declined = false; // its "yes" variant is already in the list
            }
            if (a.rec != null) {
                if (a.rec.miss && !a.won) {
                    continue; // a forced answer that did not apply: the same play as another variant
                }
                mv.cacPlayed = new ArrayList<>(a.rec.played);
            }
            if (!a.won && (a.rec != null || lim.pay)) {
                int at = mi + 1;
                if (a.rec != null) {
                    at = expandCac(node, mv, a.rec, moves, at, variants, pre);
                }
                if (lim.pay && mv.payFloats == null && (mv.cac == null || mv.cac.isEmpty())) {
                    expandPay(node, mv, a, moves, at, variants, pre);
                }
            }
            final int sizeBefore = moves.size();
            if (mv.pickName == null && !a.pickCandidates.isEmpty()) {
                int k = 0;
                for (String name : a.pickCandidates) {
                    if (k++ >= lim.targetVariants) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.pickName = name;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            if (mv.triggerRef == null && !a.triggerCandidates.isEmpty()) {
                final String led = closeLed.contains(mv) ? a.closeRef : null; // sdcc-loopclose-1119: searched already
                int k = 0, at = 0;
                for (String ref : a.triggerCandidates) {
                    if (k++ >= (lim.triggerTargets ? lim.triggerVariants : lim.targetVariants)) {
                        break;
                    }
                    if (ref.equals(led)) {
                        continue;
                    }
                    final Step v = mv.copy();
                    v.triggerRef = ref;
                    moves.add(mi + ++at, v);
                    variants.add(v);
                }
            }
            creditVariants(mv, a, moves, mi + 1, variants); // sdcc-integ2-1111 (engineLoopCredit off: nothing)
            final int added = moves.size() - sizeBefore;
            focusClassOf.put(mv, c);
            if (a.won) {
                final List<Step> path = new ArrayList<>(node.path);
                path.add(mv);
                final List<Step> w = wonVerified(path, node);
                if (w != null) {
                    return w;
                }
                continue;
            }
            if (collect != null && a.child != null && !node.passed && !mv.pass && a.child.turn == startTurn) {
                try {
                    final int score = evaluator.getStaticScore(a.child.g, a.child.me).value;
                    final List<Step> path = new ArrayList<>(node.path);
                    path.add(mv);
                    collect.add(new Cand(path, score, a.key));
                    if (collect.size() > 4 * keep) {
                        collect.sort((x, y) -> Integer.compare(y.score, x.score));
                        collect.subList(keep, collect.size()).clear();
                    }
                } catch (RuntimeException ex) {
                    // no value
                }
            }
            if (a.child == null) {
                continue; // a move that did not come to rest says nothing about its class
            }
            String gain;
            try {
                gain = focusGain(node, mv, a);
            } catch (RuntimeException ex) {
                gain = "error"; // not read: followed as a productive move
            }
            if (mv.kind == AbilKind.ATTACK) {
                gain = attackOnly ? null : gain == null ? "attack" : gain;
                if (combat != null) {
                    focusAttacks.add(combat);
                }
            }
            if (!fixed) {
                final int[] h = focusSeen.computeIfAbsent(c, k -> new int[2]);
                h[0]++;
                if (gain != null) {
                    h[1]++;
                }
            }
            if (gain != null) {
                st.focusGains++;
            } else {
                st.focusInert++;
            }
            if (TRACE) {
                ForcedWinSolver.receipt("FW_ENGINE   focus " + mv + " gain=" + gain + " left=" + left);
            }
            final int cost = gain != null ? 0 : mv.kind == AbilKind.ATTACK ? 1 : focusPrice(mv);
            if (cost > left) {
                focusCut = true;
                st.focusSkips++;
                final boolean drew = focusSig(a.child).library < focusSig(node).library;
                a.child = null;
                if (!variant && added > 0 && drew) {
                    // an unproductive draw: its forced-answer variants (which card goes back, what a trigger aims at)
                    // are left out with it
                    for (int k = 0; k < added; k++) {
                        variants.remove(moves.remove(mi + 1));
                    }
                }
                continue;
            }
            a.child.focusLeft = left - cost;
            if (!variant) {
                tried++; // the branching cap counts the moves followed, not the ones applied and left out
            }
            final List<Step> r = descendShared(node, mv, a, depth, null, 0);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): further forced-answer variants of an applied move, inserted at
     * {@code at}: "yes" to an optional trigger of ours Forge AI declined; the first trigger's targets under a "yes"; and
     * after one forced trigger target the next targeting trigger's targets (two chained targets).
     */
    private void creditVariants(Step mv, Applied a, List<Step> moves, int at, Set<Step> variants) {
        if (!lim.loopCredit || mv.pass || mv.kind == AbilKind.ATTACK || mv.kind == AbilKind.REPEAT) {
            return;
        }
        final List<String> refs = new ArrayList<>();
        final int n = TriggerTargets.chainLength(mv.triggerRef);
        if (a.declined && !TriggerTargets.saysYes(mv.triggerRef)) {
            refs.add(mv.triggerRef == null ? "Y" : "Y>" + mv.triggerRef);
        }
        final List<String> next = mv.triggerRef != null && n == 0 ? a.triggerCandidates : n == 1 ? a.nextTriggerCandidates
                : List.<String>of();
        int k = 0;
        for (String ref : next) {
            if (k++ >= (n == 1 ? lim.chainVariants : lim.triggerVariants)) {
                break;
            }
            refs.add(mv.triggerRef + ">" + ref);
        }
        int i = 0;
        for (String ref : refs) {
            final Step v = mv.copy();
            v.triggerRef = ref;
            moves.add(at + i++, v);
            variants.add(v);
        }
    }

    /**
     * R3-3 (engineOrder): as {@link #dfs0}, but the node's candidates (up to orderCap distinct moves and their variants)
     * are applied first; a win returns at once; the children are then searched in the order of one batched value pass
     * (Forge's move order on ties or a failed pass) and the branching cap counts distinct moves in that order. Children
     * past the cap are released before the descent; the kept ones count in the path-card guard while pending.
     */
    private List<Step> dfs0Ordered(Node node, int depth) {
        if (out() || depth >= lim.depth) {
            return null;
        }
        st.nodes++;
        forge.game.WorkClock.tick(forge.game.WorkClock.Site.ENGINE_NODE); // work-units-1107 (no clock = no-op)
        forge.util.IdScope.install(cloneScope(node.ids));
        LookaheadSearch.givePriority(node.g.getPhaseHandler(), node.me);
        final List<Step> moves = moves(node);
        diagNode(node, depth, moves);
        if (TRACE) {
            ForcedWinSolver.receipt("FW_ENGINE node(ordered) depth=" + depth + " path=" + node.path + " moves=" + moves);
        }
        final Set<Step> variants = new HashSet<>();
        final java.util.Map<Step, Applied> pre = new java.util.IdentityHashMap<>();
        final java.util.Map<Step, Step> baseOf = new java.util.IdentityHashMap<>();
        final List<Step> kidMoves = new ArrayList<>();
        final List<Applied> kids = new ArrayList<>();
        long heldApplied = 0;
        int distinct = 0;
        for (int mi = 0; mi < moves.size(); mi++) {
            if (out()) {
                break;
            }
            final Step mv = moves.get(mi);
            final boolean variant = variants.contains(mv) || mv.xValue >= 0;
            if (!variant && distinct >= lim.orderCap) {
                continue;
            }
            if (!variant) {
                distinct++;
                baseOf.put(mv, mv);
            } else if (!baseOf.containsKey(mv)) {
                // review #154-4: an X variant shares its X-less move's branch (as in dfs0, it does not count apart)
                Step base = mv;
                for (Step o : moves) {
                    if (o.xValue < 0 && o.hostId == mv.hostId && o.desc.equals(mv.desc) && o.costKey.equals(mv.costKey)
                            && o.targetRefs.equals(mv.targetRefs)) {
                        base = baseOf.getOrDefault(o, o);
                        break;
                    }
                }
                baseOf.put(mv, base);
            }
            final Applied a;
            if (pre.containsKey(mv)) {
                a = pre.remove(mv);
            } else {
                st.moves++;
                a = apply(node, mv);
            }
            if (a == null) {
                continue;
            }
            if (a.rec != null) {
                if (a.rec.miss && !a.won) {
                    continue;
                }
                mv.cacPlayed = new ArrayList<>(a.rec.played);
            }
            final int before = moves.size();
            if (!a.won && (a.rec != null || lim.pay)) {
                int at = mi + 1;
                if (a.rec != null) {
                    at = expandCac(node, mv, a.rec, moves, at, variants, pre);
                }
                if (lim.pay && mv.payFloats == null && (mv.cac == null || mv.cac.isEmpty())) {
                    expandPay(node, mv, a, moves, at, variants, pre);
                }
            }
            if (mv.pickName == null && !a.pickCandidates.isEmpty()) {
                int k = 0;
                for (String name : a.pickCandidates) {
                    if (k++ >= lim.targetVariants) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.pickName = name;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            if (mv.triggerRef == null && !a.triggerCandidates.isEmpty()) {
                int k = 0;
                for (String ref : a.triggerCandidates) {
                    if (k++ >= (lim.triggerTargets ? lim.triggerVariants : lim.targetVariants)) {
                        break;
                    }
                    final Step v = mv.copy();
                    v.triggerRef = ref;
                    moves.add(mi + k, v);
                    variants.add(v);
                }
            }
            creditVariants(mv, a, moves, mi + 1, variants); // sdcc-loops-1111 (off: nothing)
            for (int vi = mi + 1; vi < moves.size() && vi <= mi + (moves.size() - before); vi++) {
                final Step vs = moves.get(vi);
                if (variants.contains(vs) && !baseOf.containsKey(vs)) {
                    baseOf.put(vs, baseOf.get(mv)); // this move's new variants share its branch
                }
            }
            if (a.won) {
                final List<Step> path = new ArrayList<>(node.path);
                path.add(mv);
                pathCards -= heldApplied;
                return path;
            }
            if (collect != null && a.child != null && !node.passed && !mv.pass && a.child.turn == startTurn) {
                try {
                    final int score = evaluator.getStaticScore(a.child.g, a.child.me).value;
                    final List<Step> path = new ArrayList<>(node.path);
                    path.add(mv);
                    collect.add(new Cand(path, score, a.key));
                    if (collect.size() > 4 * keep) {
                        collect.sort((x, y) -> Integer.compare(y.score, x.score));
                        collect.subList(keep, collect.size()).clear();
                    }
                } catch (RuntimeException ex) {
                    // no value
                }
            }
            if (a.child != null) {
                kidMoves.add(mv);
                kids.add(a);
                pathCards += a.child.cards; // review #154-9: applied children count in the guard while held
                heldApplied += a.child.cards;
            }
        }
        pathCards -= heldApplied;
        for (Applied left : pre.values()) {
            left.child = null; // ranked variants never reached (the node was cut): released
        }
        // one batched value pass over the children (Forge's order kept on ties and on a failed pass)
        final Integer[] idx = new Integer[kids.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = i;
        }
        double[] v = null;
        if (kids.size() > 1) {
            final Object prevIds = forge.util.IdScope.capture();
            try {
                final List<Object> payloads = new ArrayList<>();
                for (Applied k : kids) {
                    forge.util.IdScope.install(cloneScope(k.child.ids));
                    payloads.add(lim.order.capture(lim.order.onCopy(k.child.g, k.child.me), k.child.g, k.child.me));
                }
                v = lim.order.values(payloads);
            } catch (RuntimeException ex) {
                v = null;
            } finally {
                forge.util.IdScope.install(prevIds);
            }
            if (v == null || v.length != kids.size()) {
                st.orderFails++;
                v = null;
            } else {
                st.ordered++;
                final double[] vv = v;
                java.util.Arrays.sort(idx, (x, y) -> Double.compare(vv[y], vv[x])); // stable: ties keep Forge's order
            }
        }
        if (TRACE) {
            final StringBuilder sb = new StringBuilder();
            for (Integer i : idx) {
                sb.append(kidMoves.get(i)).append('=').append(v == null ? "?" : String.format("%.3f", v[i])).append(' ');
            }
            ForcedWinSolver.receipt("FW_ENGINE   order " + sb);
        }
        // the branching cap over distinct moves, in value order; the children past it are released now
        final List<Integer> keepIdx = new ArrayList<>();
        final Set<Step> bases = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        long pending = 0;
        for (Integer i : idx) {
            final Step base = baseOf.getOrDefault(kidMoves.get(i), kidMoves.get(i));
            if (!bases.contains(base) && bases.size() >= lim.branching) {
                kids.get(i).child = null;
                continue;
            }
            bases.add(base);
            keepIdx.add(i);
            pending += kids.get(i).child.cards;
        }
        for (Integer i : keepIdx) {
            final Applied a = kids.get(i);
            if (out()) {
                a.child = null;
                continue;
            }
            pending -= a.child.cards;
            pathCards += pending; // the siblings still waiting stay alive while this child is searched
            final List<Step> r;
            try {
                r = descendShared(node, kidMoves.get(i), a, depth, null, 0);
            } finally {
                pathCards -= pending;
            }
            a.child = null;
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /**
     * A move's child (not a win): its path, the progress table and loops (cycles, loopMacro), then the DFS below it.
     * unified-search-1106 (engineVerify): with {@code luck}, a child that drew from our library ({@code libHere} cards at
     * the node) is put there for after the node's other moves instead.
     */
    private List<Step> descend(Node node, Step mv, Applied a, int depth, List<Applied> luck, int libHere) {
        a.child.path.addAll(node.path);
        a.child.path.add(mv);
        a.child.passed = node.passed || mv.pass && !mv.toEnd; // solver-gaps-1104: PASS_END rests before our turn
        a.child.loopsDone = node.loopsDone; // R2-3 (loopMacro only reads it)
        if (lim.cycles) {
            // search-bones-1015 (c): the progress table instead of the exact-key set, and loops fast-forwarded
            a.child.parent = node;
            a.child.pv = progress(a.child.g, a.child.me);
            if (lim.loopMacro) {
                // R2-3: a loop by state recurrence (any body up to loopWindow), N chosen by the search
                a.child.mk = macroKey(a.child.g, a.child.me);
                final long[] ceil = ceilings(node.g, node.me, lim.loopMacro3);
                List<Step> mb = macroBody(a.child, ceil);
                if (mb != null && done(node, mb)) {
                    mb = null; // review #152-6: this path already fast-forwarded the same loop (N = 1 continues)
                }
                if (mb != null) {
                    a.child.loopsDone = new HashSet<>(node.loopsDone == null ? Set.of() : node.loopsDone);
                    a.child.loopsDone.add(bodyKey(mb));
                    final Object fw = macroForward(a.child, mb, ceil);
                    if (fw instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Step) {
                        @SuppressWarnings("unchecked")
                        final List<Step> win = (List<Step>) fw;
                        return wonVerified(win, node); // solver-gaps-1104 (off = win); unified-search-1106 (verify)
                    }
                    @SuppressWarnings("unchecked")
                    final List<Node> cps = (List<Node>) fw;
                    long cpsCards = 0;
                    for (Node cp : cps) {
                        cp.loopsDone = a.child.loopsDone;
                        cpsCards += cp.cards;
                    }
                    for (Node cp : cps) {
                        if (out()) {
                            break;
                        }
                        if (seenDominated(cp)) {
                            st.pruned++;
                            continue;
                        }
                        // review #152-3: the DFS child and the other checkpoints stay alive while this one is searched
                        final long held = (cp.g != a.child.g ? a.child.cards : 0) + cpsCards - cp.cards;
                        pathCards += held;
                        final List<Step> r;
                        try {
                            r = dfs(cp, depth + 1);
                        } finally {
                            pathCards -= held;
                        }
                        if (r != null) {
                            return r;
                        }
                    }
                    // N = 1 (the child itself) is searched below like any child
                }
            }
            List<Step> body = loopBody(a.child, lim.longLoops);
            int played = 2;
            if (body == null && lim.longLoops) {
                body = cycleBody(a.child); // unified-search-1106: back at an ancestor's position, with progress
                played = 1;
            }
            if (body == null && lim.looseCycles) {
                body = looseCycleBody(a.child); // engine-reach-1107
                played = 1;
            }
            if (body == null && lim.loopCredit && lim.longLoops) {
                body = creditBody(a.child); // sdcc-loops-1111: back at an ancestor's position with more mana
                played = 1;
            }
            if (body != null && inOutlet && !(lim.loopCredit && lim.longLoops
                    && killRate(a.child.pv, ancestor(a.child, body.size()) == null ? null : ancestor(a.child, body.size()).pv))) {
                st.pruned++;
                return null;
            }
            if (body != null) {
                if (lim.loopCredit) {
                    final List<Step> named = byName(body); // sdcc-loops-1111
                    if (lim.focus) {
                        // sdcc-integ2-1111: the copies keep their steps' move classes (engineFocus's killer classes)
                        for (int bi = 0; bi < body.size(); bi++) {
                            final String bc = focusClassOf.get(body.get(bi));
                            if (bc != null) {
                                focusClassOf.put(named.get(bi), bc);
                            }
                        }
                    }
                    body = named;
                }
                final Forward fw = fastForward(a.child, body, played);
                if (fw.win == null && lim.loopCredit && fw.node != null && !inOutlet && fw.node.pv[4] > a.child.pv[4]) {
                    final List<Step> r = passSwing(fw.node); // sdcc-loops-1111: the loop made tokens: pass and attack
                    forge.util.IdScope.install(cloneScope(node.ids));
                    if (r != null) {
                        return r;
                    }
                }
                if (fw.win == null && lim.loopCredit && fw.node != null && !inOutlet
                        && fw.node.pv[MANA] > a.child.pv[MANA]) {
                    // sdcc-loops-1111: the loop left more mana in our pool: its sinks (an X above zero) first; then, as
                    // before, the loop from earlier nodes and the search from here
                    final List<Step> r = sinkSearch(fw.node);
                    forge.util.IdScope.install(cloneScope(node.ids));
                    if (r != null) {
                        return r;
                    }
                }
                if (fw.win == null && fw.node != null && lim.loopLethalFirst && lim.loopHoist && lim.loopOutlets && !inOutlet
                        && lethalPastBlockers(fw.node)) {
                    // sdcc-multitarget-loop-1119 (loopLethalFirst; off: nothing here): a forward that stopped at a lethal
                    // attack count tries the attack alone there first (two nodes); no win leaves the order as before
                    final List<Step> now = lethalAttack(fw.node);
                    forge.util.IdScope.install(cloneScope(node.ids));
                    if (now != null) {
                        return now;
                    }
                }
                if (fw.win != null) {
                    final List<Step> w = wonVerified(fw.win, node); // solver-gaps-1104 (off = fw.win)
                    if (w != null || lim.verify == null) {
                        return w;
                    }
                } else if (lim.loopHoist && lim.loopOutlets && !inOutlet) {
                    final List<Step> hw = hoist(a.child, body, played); // loop-exec-1107
                    forge.util.IdScope.install(cloneScope(node.ids));
                    if (hw != null) {
                        return hw;
                    }
                }
                if (fw.node != null && !seenDominated(fw.node)) {
                    // review #11: while the REPEAT node is searched, its parent link keeps the DFS child's copy too
                    final long held = fw.node.g != a.child.g ? a.child.cards : 0;
                    pathCards += held;
                    final List<Step> r;
                    try {
                        r = dfs(fw.node, depth + 1);
                    } finally {
                        pathCards -= held;
                    }
                    if (r != null) {
                        return r;
                    }
                } else {
                    st.pruned++;
                }
                return null;
            }
            if (seenDominated(a.child)) {
                st.pruned++;
                if (DIAG != null) {
                    diag("{\"e\":\"P\",\"sid\":" + diagSid + ",\"aid\":" + a.child.diagAid + ",\"why\":\"dominated\"}");
                }
                return null;
            }
        } else if (!seen.add(lim.focus ? a.key + "#" + focusLeft(a.child) : a.key)) {
            if (DIAG != null) {
                diag("{\"e\":\"P\",\"sid\":" + diagSid + ",\"aid\":" + a.child.diagAid + ",\"why\":\"seen\"}");
            }
            return null;
        }
        if (luck != null && a.child.me.getCardsIn(ZoneType.Library).size() < libHere) {
            luck.add(a); // unified-search-1106: this move drew from our library: after the moves that did not
            return null;
        }
        return dfs(a.child, depth + 1);
    }

    /** Our legal moves at a node, best first: the previous move's ability, permanents' abilities, spells, lands, attack. */
    private List<Step> moves(Node node) {
        final Game g = node.g;
        final Player me = node.me;
        final List<Step> rep = new ArrayList<>(), act = new ArrayList<>(), spells = new ArrayList<>(), lands = new ArrayList<>();
        final List<Step> wide = new ArrayList<>(); // engineX in Forge's order: wide target variants, searched last
        final Step last = node.path.isEmpty() ? null : node.path.get(node.path.size() - 1);
        final Set<String> keys = new HashSet<>();
        final List<Card> cards = new ArrayList<>();
        for (ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile,
                ZoneType.Command}) {
            cards.addAll(me.getCardsIn(z));
        }
        if (lim.libraryTop) {
            final forge.game.card.CardCollectionView lib = me.getCardsIn(ZoneType.Library);
            if (!lib.isEmpty()) {
                cards.add(lib.get(0));
            }
        }
        for (Card c : cards) {
            List<SpellAbility> all;
            try {
                all = c.getAllPossibleAbilities(me, true);
            } catch (RuntimeException e) {
                continue;
            }
            if (TRACE && c.isInZone(ZoneType.Graveyard) && !c.isLand()) {
                final StringBuilder sb = new StringBuilder();
                for (SpellAbility x : all) {
                    final SpellAbility y = x.copy(me);
                    y.setActivatingPlayer(me);
                    sb.append(" [").append(x.getDescription()).append(" | ").append(x.getPayCosts()).append(" canPlay=")
                            .append(y.canPlay()).append(" pay=").append(ComputerUtilCost.canPayCost(y, me, false)).append(']');
                }
                ForcedWinSolver.receipt("FW_ENGINE   graveyard " + c.getName() + " abilities=" + all.size() + sb);
            }
            for (SpellAbility sa0 : all) {
                if (sa0.isManaAbility()) {
                    continue;
                }
                final String desc = sa0.getDescription();
                final String costKey = sa0.getPayCosts() == null ? "" : sa0.getPayCosts().toString();
                final String k = c.getId() + "|" + desc + "|" + costKey;
                if (!keys.add(k)) {
                    continue;
                }
                if (sa0.isLandAbility()) {
                    final Step s = Step.engine(AbilKind.LAND, c.getId(), c.getName(), "land", "", false);
                    lands.add(s);
                    continue;
                }
                for (Step s : variants(g, me, c, sa0, desc, costKey)) {
                    final boolean repeat = last != null && last.hostId == s.hostId && last.desc.equals(s.desc);
                    if (repeat && (last.triggerRef != null || last.pickName != null)) {
                        // a loop: the same ability with the same forced answers first
                        final Step same = s.copy();
                        same.triggerRef = last.triggerRef;
                        same.pickName = last.pickName;
                        rep.add(same);
                    } else if (repeat && lim.costChoice && last.cacPlayed != null && !last.cacPlayed.isEmpty()
                            && s.targetRefs.equals(last.targetRefs)) {
                        // R3-4 (b): a loop: the same ability paying its cost with the same cards first
                        final Step same = s.copy();
                        same.cac = new ArrayList<>(last.cacPlayed);
                        rep.add(same);
                    }
                    (repeat ? rep : s.wideTarget ? wide : c.isInPlay() ? act : spells).add(s);
                }
            }
        }
        // one-shot mana (a source that sacrifices itself): float it in a colour some spell of ours needs
        int needed = 0;
        for (ZoneType z : new ZoneType[] {ZoneType.Hand, ZoneType.Graveyard}) {
            for (Card c : me.getCardsIn(z)) {
                for (forge.card.mana.ManaCostShard sh : c.getManaCost()) {
                    for (int i = 0; i < 5; i++) {
                        if (sh.isColor(ForcedWinModel.FORGE_COLOR[i])) {
                            needed |= 1 << i;
                        }
                    }
                }
            }
        }
        final List<Step> floats = new ArrayList<>();
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            for (SpellAbility m : c.getManaAbilities()) {
                if (m.getPayCosts() == null || m.getPayCosts().getCostParts().stream().noneMatch(
                        p -> p instanceof forge.game.cost.CostSacrifice cs && cs.payCostFromSource())) {
                    continue;
                }
                final SpellAbility mc = ForcedWinProbe.countedCopy(m, me);
                mc.setActivatingPlayer(me);
                if (!mc.canPlay() || !ComputerUtilCost.canPayCost(mc, me, false) || mc.getManaPart() == null) {
                    continue;
                }
                for (int i = 0; i < 5; i++) {
                    if ((needed & (1 << i)) != 0 && mc.canProduce(ForcedWinModel.SHORT[i])) {
                        final Step f = Step.floatMana(c.getId(), c.getName(), m.getDescription(), i);
                        if (keys.add("float|" + c.getId() + "|" + i)) {
                            floats.add(f);
                        }
                    }
                }
            }
        }
        if (lim.loopMacro) {
            // R2-3: tapping an untapped nonland mana permanent (no sacrifice) is a move too: a loop that untaps its own
            // source (an untap ability, a flicker) starts with it. One float per source, in the first colour it makes.
            for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
                if (c.isLand() || c.isTapped()) {
                    continue;
                }
                for (SpellAbility m : c.getManaAbilities()) {
                    if (m.getPayCosts() == null || m.getPayCosts().getCostParts().stream().anyMatch(
                            p -> p instanceof forge.game.cost.CostSacrifice)) {
                        continue;
                    }
                    final SpellAbility mc = ForcedWinProbe.countedCopy(m, me);
                    mc.setActivatingPlayer(me);
                    if (!mc.canPlay() || !ComputerUtilCost.canPayCost(mc, me, false) || mc.getManaPart() == null) {
                        continue;
                    }
                    int colour = -1;
                    for (int i = 0; i < 6 && colour < 0; i++) {
                        if (mc.canProduce(ForcedWinModel.SHORT[i])) {
                            colour = i;
                        }
                    }
                    if (colour >= 0 && keys.add("float|" + c.getId() + "|" + colour)) {
                        floats.add(Step.floatMana(c.getId(), c.getName(), m.getDescription(), colour));
                    }
                    break;
                }
            }
        }
        if (lim.floatMana) {
            floatMoves(me, needed, keys, floats);
        }
        final List<Step> xZero = new ArrayList<>();
        if (lim.loopCredit) {
            // sdcc-loops-1111: a land just played is tapped for mana first when a sacrifice cost of ours could take it
            // (its mana is otherwise lost with it); a move whose X can only be zero waits behind the node's other moves
            final Step lf = last != null && last.kind == AbilKind.LAND ? landFloat(g, me, last.hostId, needed) : null;
            if (lf != null && keys.add("float|" + lf.hostId + "|" + lf.floatColor)) {
                rep.add(0, lf);
            }
            for (List<Step> xs : List.of(act, spells)) {
                for (java.util.Iterator<Step> it = xs.iterator(); it.hasNext();) {
                    final Step m = it.next();
                    if (m.xZero) {
                        xZero.add(m);
                        it.remove();
                    }
                }
            }
        }
        final List<Step> out = new ArrayList<>(rep);
        if (lim.floatFirst) {
            for (java.util.Iterator<Step> it = floats.iterator(); it.hasNext();) {
                final Step f = it.next();
                final Card src = g.findById(f.hostId);
                if (src != null && !sacrificesSelf(src, f.desc)) {
                    out.add(f);
                    it.remove();
                }
            }
        }
        out.addAll(act);
        out.addAll(spells);
        out.addAll(floats);
        out.addAll(lands);
        out.addAll(xZero); // sdcc-loops-1111 (off: empty)
        if (node.afterLoop != null) {
            // R2-3 (the outlet search): after a loop's checkpoint its body's own moves are not searched again
            final Set<String> bodyKeys = new HashSet<>();
            for (Step b : node.afterLoop) {
                bodyKeys.add(b.kind + "|" + b.hostName + "|" + b.desc + "|" + b.floatColor);
            }
            out.removeIf(m -> bodyKeys.contains(m.kind + "|" + m.hostName + "|" + m.desc + "|" + m.floatColor));
        }
        if (!node.passed && lim.cycles && oppDecked(me)) {
            // (c): an opponent with no library loses at their draw: passing is the first move, in the this-turn
            // phase too (a mill loop's kill is the pass; the engine still plays their turn up to the draw)
            out.add(0, Step.PASS);
        } else if (!node.passed && lim.passTurn && node.path.size() > 0 && node.path.get(node.path.size() - 1).toEnd) {
            // solver-gaps-1104: right after PASS_END, a plain PASS is the root's own PASS line again (nothing done in their
            // end step): not offered; after a move there it is (below)
        } else if (!node.passed && lim.passTurn) {
            if (lim.passFirst) {
                // solver-gaps-1104: the pass first in the turn-crossing pass (not behind the cap), at our turn's nodes and
                // at a PASS_END node in their end step alike
                out.add(0, Step.PASS);
            } else {
                out.add(Step.PASS);
            }
            if (lim.passToEnd && lim.anyWindow && g.getPhaseHandler().isPlayerTurn(me)
                    && (g.getPhaseHandler().is(PhaseType.MAIN1) || g.getPhaseHandler().is(PhaseType.MAIN2))) {
                // solver-gaps-1104: also pass to the opponent's end step (an instant-speed window before our turn)
                out.add(lim.passFirst ? 1 : out.size(), Step.PASS_END);
            }
        }
        // R3-5: a root outside our turn (a response at their main phase) never attacks there (off: the root is ours)
        if (g.getPhaseHandler().is(PhaseType.MAIN1) && canAttack(me)
                && (!lim.stack && !lim.everyWindow || g.getPhaseHandler().isPlayerTurn(me))) {
            final Step atk = Step.engine(AbilKind.ATTACK, -1, "attack", "attack", "", false);
            if (lethalOnBoard(me)) {
                out.add(0, atk);
            } else {
                out.add(atk);
            }
        }
        if (!wide.isEmpty()) {
            if (node.afterLoop != null) {
                final Set<String> bodyKeys = new HashSet<>();
                for (Step b : node.afterLoop) {
                    bodyKeys.add(b.kind + "|" + b.hostName + "|" + b.desc + "|" + b.floatColor);
                }
                wide.removeIf(m -> bodyKeys.contains(m.kind + "|" + m.hostName + "|" + m.desc + "|" + m.floatColor));
            }
            out.addAll(wide);
        }
        if (lim.rootHosts != null && node.path.isEmpty()) {
            out.removeIf(m -> !lim.rootHosts.contains(m.hostId)); // sdcc-bridge-1111
        }
        return out;
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): the float of the untapped land {@code id} of ours (a colour our cards
     * need, else its first), when an activated ability of a permanent of ours has a sacrifice cost this land could pay.
     * Null when there is none.
     */
    private static Step landFloat(Game g, Player me, int id, int needed) {
        final Card land = g.findById(id);
        if (land == null || !land.isInPlay() || !land.isLand() || land.isTapped() || land.getController() != me) {
            return null;
        }
        boolean outlet = false;
        scan:
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            for (SpellAbility sa : c.getSpellAbilities()) {
                if (!sa.isActivatedAbility() || sa.getPayCosts() == null) {
                    continue;
                }
                for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
                    if (part instanceof forge.game.cost.CostSacrifice cs && (cs.payCostFromSource() ? c == land
                            : land.isValid(cs.getType().split(";"), me, c, sa))) {
                        outlet = true;
                        break scan;
                    }
                }
            }
        }
        if (!outlet) {
            return null;
        }
        for (SpellAbility m : land.getManaAbilities()) {
            if (m.getPayCosts() == null) {
                continue;
            }
            final SpellAbility mc = ForcedWinProbe.countedCopy(m, me);
            mc.setActivatingPlayer(me);
            if (!mc.canPlay() || !ComputerUtilCost.canPayCost(mc, me, false) || mc.getManaPart() == null) {
                continue;
            }
            int first = -1;
            for (int i = 0; i < 6; i++) {
                if (!mc.canProduce(ForcedWinModel.SHORT[i])) {
                    continue;
                }
                if (i < 5 && (needed & (1 << i)) != 0) {
                    return Step.floatMana(land.getId(), land.getName(), m.getDescription(), i);
                }
                if (first < 0) {
                    first = i;
                }
            }
            if (first >= 0) {
                return Step.floatMana(land.getId(), land.getName(), m.getDescription(), first);
            }
        }
        return null;
    }

    /**
     * engine-reach-1107 ({@link Limits#floatMana}): tap-only mana abilities of our untapped nonland permanents, one move per
     * source name and colour: the colours our cards need that the source makes, else its first.
     */
    private static void floatMoves(Player me, int needed, Set<String> keys, List<Step> floats) {
        final Set<String> classes = new HashSet<>();
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c.isLand() || !classes.add(c.getName() + c.isTapped())) {
                continue;
            }
            for (SpellAbility m : c.getManaAbilities()) {
                if (m.getPayCosts() == null) {
                    continue;
                }
                final SpellAbility mc = ForcedWinProbe.countedCopy(m, me);
                mc.setActivatingPlayer(me);
                if (!mc.canPlay() || !ComputerUtilCost.canPayCost(mc, me, false) || mc.getManaPart() == null) {
                    continue;
                }
                int first = -1;
                boolean any = false;
                for (int i = 0; i < 6; i++) {
                    if (!mc.canProduce(ForcedWinModel.SHORT[i])) {
                        continue;
                    }
                    if (first < 0) {
                        first = i;
                    }
                    if (i < 5 && (needed & (1 << i)) != 0) {
                        any = true;
                        if (keys.add("float|" + c.getId() + "|" + i)) {
                            floats.add(Step.floatMana(c.getId(), c.getName(), m.getDescription(), i));
                        }
                    }
                }
                if (!any && first >= 0 && keys.add("float|" + c.getId() + "|" + first)) {
                    floats.add(Step.floatMana(c.getId(), c.getName(), m.getDescription(), first));
                }
            }
        }
    }

    /** Whether the mana ability with this description sacrifices its source. */
    private static boolean sacrificesSelf(Card c, String desc) {
        for (SpellAbility m : c.getManaAbilities()) {
            if (m.getDescription().equals(desc) && m.getPayCosts() != null && m.getPayCosts().getCostParts().stream().anyMatch(
                    p -> p instanceof forge.game.cost.CostSacrifice cs && cs.payCostFromSource())) {
                return true;
            }
        }
        return false;
    }

    private static boolean oppDecked(Player me) {
        for (Player o : me.getOpponents()) {
            if (o.getCardsIn(ZoneType.Library).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean canAttack(Player me) {
        for (Card c : me.getCreaturesInPlay()) {
            for (Player o : me.getOpponents()) {
                if (CombatUtil.canAttack(c, o)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * (c): our attackers' power, less the strongest few that the opponent's untapped creatures could block, covers the
     * opponent's life (in our first main phase). Used to end a loop's fast-forward, not to order moves.
     */
    private static boolean lethalPastBlockers(Node n) {
        final Player me = n.me;
        if (!n.g.getPhaseHandler().is(PhaseType.MAIN1)) {
            return false;
        }
        Player opp = null;
        for (Player o : me.getOpponents()) {
            opp = o;
        }
        if (opp == null) {
            return false;
        }
        final List<Integer> pw = new ArrayList<>();
        for (Card c : me.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c, opp)) {
                pw.add(Math.max(0, c.getNetCombatDamage()));
            }
        }
        int blockers = 0;
        for (Card c : opp.getCreaturesInPlay()) {
            if (!c.isTapped()) {
                blockers++;
            }
        }
        pw.sort(java.util.Collections.reverseOrder());
        int power = 0;
        for (int i = blockers; i < pw.size(); i++) {
            power += pw.get(i);
        }
        return power >= opp.getLife();
    }

    private static boolean lethalOnBoard(Player me) {
        int power = 0;
        Player opp = null;
        for (Player o : me.getOpponents()) {
            opp = o;
        }
        if (opp == null) {
            return false;
        }
        for (Card c : me.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c, opp)) {
                power += Math.max(0, c.getNetCombatDamage());
            }
        }
        return power >= opp.getLife();
    }

    /** One step per target variant of a legal ability; with {@link Limits#xChoice} also its X variants (R3-4 a). */
    private List<Step> variants(Game g, Player me, Card c, SpellAbility sa0, String desc, String costKey) {
        final List<Step> out = variants0(g, me, c, sa0, desc, costKey);
        if (lim.loopCredit && !lim.xChoice && !out.isEmpty()) {
            return creditX(out, sa0, me); // sdcc-loops-1111
        }
        if (!lim.xChoice || out.isEmpty()) {
            return out;
        }
        final int max;
        try {
            final forge.game.cost.Cost pc = sa0.getPayCosts();
            if (pc == null || !pc.hasManaCost() || pc.getTotalMana().countX() == 0) {
                return out;
            }
            final SpellAbility sa = sa0.copy(me);
            sa.setActivatingPlayer(me);
            max = forge.ai.ComputerUtilMana.determineLeftoverMana(sa, me, false);
        } catch (RuntimeException e) {
            return out;
        }
        final List<Step> all = new ArrayList<>(out);
        for (Step base : out) {
            for (int x : xValues(max, lim.xVariants)) {
                final Step v = base.copy();
                v.xValue = x;
                all.add(v);
            }
        }
        return all;
    }

    /**
     * sdcc-loops-1111 ({@link Limits#loopCredit}): an ability with X in its mana cost is offered first at the largest X
     * our mana pays (pool and sources), then as Forge AI pays it; when that X is zero the moves are marked to go last.
     */
    private List<Step> creditX(List<Step> out, SpellAbility sa0, Player me) {
        final int x;
        try {
            final forge.game.cost.Cost pc = sa0.getPayCosts();
            if (pc == null || !pc.hasManaCost() || pc.getTotalMana().countX() == 0) {
                return out;
            }
            final SpellAbility sa = sa0.copy(me);
            sa.setActivatingPlayer(me);
            x = forge.ai.ComputerUtilMana.determineLeftoverMana(sa, me, false); // the X itself (each X of the cost is counted)
        } catch (RuntimeException e) {
            return out;
        }
        if (x <= 0) {
            for (Step base : out) {
                base.xZero = true;
            }
            return out;
        }
        final List<Step> all = new ArrayList<>();
        for (Step base : out) {
            final Step v = base.copy();
            v.xValue = x;
            all.add(v);
        }
        all.addAll(out);
        return all;
    }

    /**
     * R3-4 (a): the X values searched for an X cost our mana pays up to {@code max}: every value when there are at most
     * {@code k}, else max, max-1, 3max/4, max/2, max/4, 2, 1, 0 (largest first, deduped).
     */
    static List<Integer> xValues(int max, int k) {
        final List<Integer> xs = new ArrayList<>();
        if (max < 0) {
            return xs;
        }
        if (max + 1 <= k) {
            for (int x = max; x >= 0; x--) {
                xs.add(x);
            }
            return xs;
        }
        for (int x : new int[] {max, max - 1, 3 * max / 4, max / 2, max / 4, 2, 1, 0}) {
            if (x >= 0 && x <= max && !xs.contains(x)) {
                xs.add(x);
            }
        }
        return xs;
    }

    private List<Step> variants0(Game g, Player me, Card c, SpellAbility sa0, String desc, String costKey) {
        final List<Step> out = new ArrayList<>();
        final SpellAbility sa = ForcedWinProbe.countedCopy(sa0, me);
        sa.setActivatingPlayer(me);
        if (!sa.canPlay() || !ComputerUtilCost.canPayCost(sa, me, false)) {
            return out;
        }
        if (!ForcedWinProbe.targetsAnything(sa)) {
            out.add(Step.engine(AbilKind.ENGINE, c.getId(), c.getName(), desc, costKey, sa.isSpell()));
            return out;
        }
        final Set<String> tried = new HashSet<>();
        // Forge AI's own targets
        try {
            final SpellAbility ai = sa0.copy(me);
            ai.setActivatingPlayer(me);
            if (((PlayerControllerAi) me.getController()).getAi().canPlaySa(ai) == AiPlayDecision.WillPlay
                    && ai.isTargetNumberValid()) {
                final Step s = Step.engine(AbilKind.ENGINE, c.getId(), c.getName(), desc, costKey, sa.isSpell());
                s.targetRefs.addAll(refs(ai));
                if (tried.add(s.targetRefs.toString())) {
                    out.add(s);
                }
            }
        } catch (RuntimeException e) {
            // no AI targets
        }
        // single-target abilities: each of a few of our own permanents, then each player
        final SpellAbility slot = LookaheadSearch.singleTargetSlot(sa);
        if (slot != null && firstTargeting(sa) == slot) {
            int n = 0;
            final List<GameObject> cands = new ArrayList<>();
            if (lim.order != null) {
                // R3-3 (and D8: engineX): every legal single target is a candidate (players, then every permanent), up
                // to orderCap, not a fixed few of our own permanents (which left the opponent out when we had three)
                cands.addAll(g.getPlayers());
                cands.addAll(g.getCardsIn(ZoneType.Battlefield));
            } else if (lim.xChoice) {
                // D8 in Forge's order (review fix, the kiki flip of the ladder-frequency run): players, our permanents,
                // then the rest; past the first targetVariants the variants are wide (searched after the node's other
                // moves), so 24 targets of one ability no longer fill the branching cap ahead of every other move
                cands.addAll(g.getPlayers());
                cands.addAll(me.getCardsIn(ZoneType.Battlefield));
                for (Card p : g.getCardsIn(ZoneType.Battlefield)) {
                    if (!p.getController().equals(me)) {
                        cands.add(p);
                    }
                }
            } else {
                if (lim.oppTargets) {
                    cands.addAll(me.getOpponents()); // engine-reach-1107
                }
                for (Card p : me.getCardsIn(ZoneType.Battlefield)) {
                    cands.add(p);
                }
                cands.addAll(g.getPlayers());
            }
            final int cap = lim.order != null || lim.xChoice ? lim.orderCap : lim.targetVariants;
            for (GameObject o : cands) {
                if (n >= cap) {
                    break;
                }
                if (!slot.canTarget(o)) {
                    continue;
                }
                final String ref = "0:" + LookaheadSearch.targetRef(g, o);
                if (!tried.add(List.of(ref).toString())) {
                    continue;
                }
                final Step s = Step.engine(AbilKind.ENGINE, c.getId(), c.getName(), desc, costKey, sa.isSpell());
                s.targetRefs.add(ref);
                s.wideTarget = lim.order == null && lim.xChoice && n >= lim.targetVariants;
                out.add(s);
                n++;
            }
        }
        return out;
    }

    private static SpellAbility firstTargeting(SpellAbility sa) {
        for (SpellAbility l = sa; l != null; l = l.getSubAbility()) {
            if (l.usesTargeting()) {
                return l;
            }
        }
        return null;
    }

    /** The targets an ability holds, as "link:ref" strings. */
    static List<String> refs(SpellAbility sa) {
        final List<String> out = new ArrayList<>();
        int link = 0;
        for (SpellAbility l = sa; l != null; l = l.getSubAbility(), link++) {
            if (!l.usesTargeting()) {
                continue;
            }
            for (GameObject o : l.getTargets()) {
                out.add(link + ":" + LookaheadSearch.targetRef(sa.getHostCard().getGame(), o));
            }
        }
        return out;
    }

    /** Set an ability's targets from refs; false when one is missing or illegal. */
    static boolean applyRefs(SpellAbility sa, List<String> refs, Game g) {
        int link = 0;
        for (SpellAbility l = sa; l != null; l = l.getSubAbility(), link++) {
            if (!l.usesTargeting()) {
                continue;
            }
            boolean any = false;
            for (String r : refs) {
                final int colon = r.indexOf(':');
                if (Integer.parseInt(r.substring(0, colon)) != link) {
                    continue;
                }
                if (!any) {
                    l.resetTargets();
                    any = true;
                }
                if (!LookaheadSearch.applyTarget(l, r.substring(colon + 1), g)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The first targeting trigger of ours in a step's window: its legal targets are recorded (our own tapped
     * permanents with an activated ability first: re-enabling an engine; then our other permanents; then the
     * opponent's), and when a forced target is given it is put on the stack with that target instead of Forge AI's.
     */
    /**
     * labeller-v2 (a): the variants of {@code mv} at each of its free choice points j (prefix = the answers it played
     * before j, then one other answer at j): each is applied now and ranked by the static value of the position after
     * the move (a win first, a failed move last; ties in enumeration order); the best cacVariants - 1 (Forge AI's own
     * answer is {@code mv} itself) go into {@code moves} at {@code at}, their results kept in {@code pre}. Returns the
     * next insertion index.
     */
    private int expandCac(Node node, Step mv, ForcedWinChoices.Recorder rec, List<Step> moves, int at, Set<Step> variants,
            java.util.Map<Step, Applied> pre) {
        for (int pi = 0; pi < rec.freeAt.size(); pi++) {
            final int j = rec.freeAt.get(pi);
            final List<String> cands = rec.candidates.get(pi);
            if (cands.size() < 2) {
                continue;
            }
            final List<Object[]> ranked = new ArrayList<>();
            for (int ci = 1; ci < cands.size(); ci++) {
                if (out()) {
                    break;
                }
                final Step v = mv.copy();
                v.cac = new ArrayList<>(rec.played.subList(0, j));
                v.cac.add(cands.get(ci));
                v.cacPlayed = null;
                st.moves++;
                st.cacApplies++;
                final Applied av = apply(node, v);
                if (av == null || av.rec != null && av.rec.miss && !av.won) {
                    continue;
                }
                long score;
                if (av.won) {
                    score = Long.MAX_VALUE;
                } else if (av.child == null) {
                    score = Long.MIN_VALUE;
                } else {
                    try {
                        score = evaluator.getStaticScore(av.child.g, av.child.me).value;
                    } catch (RuntimeException ex) {
                        score = Long.MIN_VALUE;
                    }
                }
                ranked.add(new Object[] {score, ci, v, av});
            }
            ranked.sort((x, y) -> {
                final int c = Long.compare((Long) y[0], (Long) x[0]);
                return c != 0 ? c : Integer.compare((Integer) x[1], (Integer) y[1]);
            });
            for (int k = 0; k < ranked.size(); k++) {
                final Step v = (Step) ranked.get(k)[2];
                final Applied av = (Applied) ranked.get(k)[3];
                if (k >= lim.cacVariants - 1 && !ForcedWinChoices.MODE.equals(ForcedWinChoices.kindOf(cands.get((Integer) ranked.get(k)[1])))) {
                    av.child = null; // dropped by rank: released (owner-misplays-1113: a mode set is never dropped by rank)
                    continue;
                }
                moves.add(at++, v);
                variants.add(v);
                pre.put(v, av);
            }
        }
        return at;
    }

    /**
     * labeller-v2 (e): payment variants of {@code mv}: each distinct untapped remainder of our untapped one-tap land
     * sources after paying its mana cost (by the sorted names left untapped), other than Forge AI's own payment's, up
     * to payVariants - 1; a variant floats its sources first (FLOAT steps) and Forge AI pays from the pool. Costs with
     * X, hybrid, Phyrexian or snow pips are left to Forge AI (stated gap).
     */
    private void expandPay(Node node, Step mv, Applied a, List<Step> moves, int at, Set<Step> variants,
            java.util.Map<Step, Applied> pre) {
        if (mv.pass || mv.kind == AbilKind.ATTACK || mv.kind == AbilKind.FLOAT || mv.kind == AbilKind.LAND
                || mv.kind == AbilKind.REPEAT) {
            return;
        }
        final List<Step> plans;
        final Object prevIds = forge.util.IdScope.capture();
        try {
            forge.util.IdScope.install(cloneScope(node.ids));
            plans = paymentPlans(node.g, node.me, mv, a);
        } catch (RuntimeException ex) {
            return;
        } finally {
            forge.util.IdScope.install(prevIds); // review S3: restored
        }
        for (Step v : plans) {
            moves.add(at++, v);
            variants.add(v);
        }
    }

    /** The payment variants of {@code mv} at {@code g} (see {@link #expandPay}). */
    private List<Step> paymentPlans(Game g, Player me, Step mv, Applied a) {
        final List<Step> out = new ArrayList<>();
        final SpellAbility sa = ForcedWinSolver.Follower.locate(g, me, mv);
        if (sa == null || sa.getPayCosts() == null || !sa.getPayCosts().hasManaCost()) {
            return out;
        }
        final forge.card.mana.ManaCost mc = sa.getPayCosts().getTotalMana();
        if (mc == null || mc.countX() > 0) {
            return out;
        }
        final List<Integer> need = new ArrayList<>(); // colour index per coloured pip (5 = {C})
        for (forge.card.mana.ManaCostShard sh : mc) {
            if (sh == forge.card.mana.ManaCostShard.COLORLESS) {
                need.add(ForcedWinModel.C);
            } else if (sh.isMonoColor() && !sh.isOr2Generic() && !sh.isPhyrexian() && !sh.isSnow()
                    && Integer.bitCount(sh.getColorMask() & 0x1f) == 1) {
                need.add(Integer.numberOfTrailingZeros(sh.getColorMask()));
            } else if (!sh.isGeneric() || sh.isSnow() || sh.isOr2Generic()) {
                return out;
            }
        }
        final int total = need.size() + mc.getGenericCost();
        final Card host = g.findById(mv.hostId);
        final List<Card> src = new ArrayList<>();
        final java.util.Map<Integer, Integer> masks = new java.util.HashMap<>();
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) {
            if (c == host || !c.isLand() || c.isTapped()) {
                continue;
            }
            int mask = 0;
            for (SpellAbility ma : c.getManaAbilities()) {
                if (ma.getPayCosts() == null || !ma.getPayCosts().hasTapCost() || ma.getPayCosts().getCostParts().size() != 1) {
                    continue;
                }
                for (int col = 0; col < 6; col++) {
                    if (ma.canProduce(ForcedWinModel.SHORT[col])) {
                        mask |= 1 << col;
                    }
                }
            }
            if (mask != 0) {
                src.add(c);
                masks.put(c.getId(), mask);
            }
        }
        if (total == 0 || src.size() <= total) {
            return out; // no choice of sources (or other mana pays: Forge AI's)
        }
        src.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
        // Forge AI's own remainder: which of these sources its payment left untapped
        final java.util.Set<String> seen = new java.util.HashSet<>();
        if (a.child != null) {
            final List<Card> left = new ArrayList<>();
            for (Card c : src) {
                final Card cc = a.child.g.findById(c.getId());
                if (cc != null && cc.isInPlay() && !cc.isTapped()) {
                    left.add(c);
                }
            }
            seen.add(ForcedWinChoices.remainderKey(left));
        }
        final List<List<Card>> sets = new ArrayList<>();
        ChooseACard.combos(src, total, 512, sets::add);
        for (List<Card> set : sets) {
            if (out.size() >= lim.payVariants - 1) {
                break;
            }
            final int[] colour = assign(set, need, masks);
            if (colour == null) {
                continue;
            }
            final List<Card> left = new ArrayList<>(src);
            left.removeAll(set);
            if (!seen.add(ForcedWinChoices.remainderKey(left))) {
                continue;
            }
            final Step v = mv.copy();
            v.payFloats = new ArrayList<>();
            for (int i = 0; i < set.size(); i++) {
                v.payFloats.add(Step.floatMana(set.get(i).getId(), set.get(i).getName(), "", colour[i]));
            }
            out.add(v);
        }
        return out;
    }

    /** A colour per source paying {@code need} (coloured pips) with the rest generic, or null (backtracking). */
    static int[] assign(List<Card> set, List<Integer> need, java.util.Map<Integer, Integer> masks) {
        final int[] colour = new int[set.size()];
        java.util.Arrays.fill(colour, -1);
        if (!assignRec(set, need, masks, 0, colour)) {
            return null;
        }
        for (int i = 0; i < colour.length; i++) {
            if (colour[i] < 0) {
                final int m = masks.get(set.get(i).getId());
                colour[i] = (m & (1 << ForcedWinModel.C)) != 0 ? ForcedWinModel.C : Integer.numberOfTrailingZeros(m);
            }
        }
        return colour;
    }

    private static boolean assignRec(List<Card> set, List<Integer> need, java.util.Map<Integer, Integer> masks, int k,
            int[] colour) {
        if (k >= need.size()) {
            return true;
        }
        final int col = need.get(k);
        for (int i = 0; i < set.size(); i++) {
            if (colour[i] < 0 && (masks.get(set.get(i).getId()) & (1 << col)) != 0) {
                colour[i] = col;
                if (assignRec(set, need, masks, k + 1, colour)) {
                    return true;
                }
                colour[i] = -1;
            }
        }
        return false;
    }

    static final class TriggerTargets {
        final String forced;
        boolean seen;
        List<String> candidates = List.of();
        /** The host of the trigger we forced (its optional "you may" is then answered yes). */
        Card forcedHost;

        boolean confirms(forge.game.trigger.WrappedAbility w) {
            if (w == null || w.getHostCard() == null) {
                return false;
            }
            if (forcedHost != null && w.getHostCard().getId() == forcedHost.getId()) {
                return true;
            }
            return forcedHosts != null && forcedHosts.contains(w.getHostCard().getId());
        }

        /**
         * sdcc-loops-1111 (engineLoopCredit): the forced answer in trigger order. {@link #forced} is ">"-separated: "Y"
         * answers our optional triggers yes; each other part is the target of the next targeting trigger of ours in the
         * step's window (two chained targets: "C33>C32"). A single ref (every line made with the key off) is one part.
         */
        final List<String> chain = new ArrayList<>();
        boolean yes;
        /** The targeting triggers of ours seen in this window, and the hosts forced after the first. */
        int level;
        Set<Integer> forcedHosts;
        /** Engine only (set by MoveAi under loopCredit): also record the targets of the trigger after the forced ones. */
        boolean deep;
        List<String> nextCandidates = List.of();
        /** Engine only: Forge AI declined an optional trigger of ours in this window. */
        boolean declined;
        /**
         * sdcc-loopclose-1119 (engine only, loopCloseFirst; 0 = off): the move's host, untapped before the move. When the
         * first targeting trigger of ours can target it and the move left it tapped, {@link #closeRef} is its candidate
         * ref, unless the trigger's effect is harmful ({@link #closeHarm}).
         */
        int closeHost;
        String closeRef;
        boolean closeHarm;

        /**
         * sdcc-loopclose-1119: the trigger's effect on its target is harmful to the target's controller: a targeting part
         * whose effect line-own-target-1119 classifies as harm ({@link LineOwnTarget#harm}: damage, destroy, -N/-N, a
         * removal that does not come back, a bounce, a sacrifice), in the ability or any part it reaches. Unreadable =
         * harmful (the variant is then not led).
         */
        static boolean harmful(SpellAbility sa) {
            try {
                final SpellAbility root = sa instanceof forge.game.trigger.WrappedAbility w ? w.getWrappedAbility() : sa;
                for (SpellAbility p : LineOwnTarget.tree(root)) {
                    if (p.usesTargeting() && LineOwnTarget.harm(p) != null) {
                        return true;
                    }
                }
                return false;
            } catch (RuntimeException e) {
                return true;
            }
        }

        /** sdcc-loops-1111: our own optional trigger while the step says yes. */
        boolean confirmsOwn(forge.game.trigger.WrappedAbility w, Player me) {
            return yes && ownOptional(w, me);
        }

        static boolean ownOptional(forge.game.trigger.WrappedAbility w, Player me) {
            return w != null && !w.isMandatory() && w.getHostCard() != null && w.getActivatingPlayer() == me;
        }

        /** The number of forced targets in a trigger ref, and whether it says yes to optional triggers. */
        static int chainLength(String ref) {
            int n = 0;
            if (ref != null) {
                for (String t : ref.split(">")) {
                    n += t.equals("Y") ? 0 : 1;
                }
            }
            return n;
        }

        static boolean saysYes(String ref) {
            return ref != null && (ref.equals("Y") || ref.startsWith("Y>"));
        }

        TriggerTargets(String forced) {
            this.forced = forced;
            if (forced != null) {
                for (String t : forced.split(">")) {
                    if (t.equals("Y")) {
                        yes = true;
                    } else {
                        chain.add(t);
                    }
                }
            }
        }

        /**
         * kill-line-1106 (engineTriggerTargets; false = off, the classic three-way order): every legal target class
         * (see {@link #wideCandidates}), at most {@link #cap}; a forced ref "C<id>+F<colour>" floats that mana source's
         * mana in response to the trigger (it resolves after: an untap of a source we just tapped for mana).
         */
        boolean wide;
        int cap = 8;
        /** kill-line-1106: the forced float of a "+F" ref could not be played (the move fails: no silent change). */
        boolean floatFailed;

        /** Handle the forced trigger (played here); the rest go back to Forge AI. */
        List<SpellAbility> apply(Game g, Player me, List<SpellAbility> abilities) {
            // sdcc-loops-1111: past the first targeting trigger only a chained ref or the engine's deep record goes on
            final boolean more = chain.size() > 1 || deep;
            if (seen && !more) {
                return abilities;
            }
            final List<SpellAbility> rest = new ArrayList<>();
            for (SpellAbility sa : abilities) {
                final SpellAbility slot = seen && !more || !sa.isTrigger() || sa.getActivatingPlayer() != me ? null
                        : LookaheadSearch.singleTargetSlot(sa);
                if (slot == null || firstTargeting(sa) != slot) {
                    rest.add(sa);
                    continue;
                }
                final int lv = level++;
                if (lv > 0) {
                    // sdcc-loops-1111: the next trigger in the chain: its forced target, or (engine) its candidates
                    if (lv < chain.size()) {
                        final String f = chain.get(lv);
                        final int fl2 = f.indexOf("+F");
                        final String ref2 = fl2 < 0 ? f : f.substring(0, fl2);
                        if (LookaheadSearch.applyTarget(slot, ref2, g) && sa.isTargetNumberValid()) {
                            if (forcedHosts == null) {
                                forcedHosts = new HashSet<>();
                            }
                            forcedHosts.add(sa.getHostCard().getId());
                            forge.ai.ComputerUtil.playStack(sa, me, g);
                            if (fl2 >= 0) {
                                final SpellAbility m = ChooseACard.floatSa(g, me, Integer.parseInt(ref2.substring(1)),
                                        Integer.parseInt(f.substring(fl2 + 2)));
                                if (m == null || !forge.ai.ComputerUtil.handlePlayingSpellAbility(me, m, null)) {
                                    floatFailed = true;
                                }
                            }
                            continue;
                        }
                    } else if (deep && lv == chain.size() && nextCandidates.isEmpty()) {
                        nextCandidates = wide ? wideCandidates(g, me, sa, slot, true) : List.of();
                        if (TRACE) {
                            ForcedWinSolver.receipt("FW_ENGINE   trigger#" + lv + " " + sa.getHostCard().getName() + " candidates "
                                    + nextCandidates);
                        }
                    }
                    rest.add(sa);
                    continue;
                }
                seen = true;
                final List<String> ours = new ArrayList<>(), mine = new ArrayList<>(), theirs = new ArrayList<>();
                for (Card c : g.getCardsIn(ZoneType.Battlefield)) {
                    if (!slot.canTarget(c)) {
                        continue;
                    }
                    final String ref = "C" + c.getId();
                    if (c.getController() == me && c.isTapped() && hasTapAbility(c)) {
                        ours.add(ref);
                    } else if (c.getController() == me) {
                        mine.add(ref);
                    } else {
                        theirs.add(ref);
                    }
                }
                final List<String> all = new ArrayList<>(ours);
                all.addAll(mine);
                all.addAll(theirs);
                candidates = wide ? wideCandidates(g, me, sa, slot) : all;
                if (closeHost > 0) {
                    // sdcc-loopclose-1119: the move tapped its host, and this trigger can target it
                    final Card h = g.findById(closeHost);
                    final String hr = "C" + closeHost;
                    if (h != null && h.isTapped() && h.getController() == me && slot.canTarget(h) && candidates.contains(hr)) {
                        if (harmful(sa)) {
                            closeHarm = true;
                        } else {
                            closeRef = hr;
                        }
                    }
                }
                if (TRACE) {
                    final StringBuilder sb = new StringBuilder();
                    for (String r : all) {
                        final Card c = g.findById(Integer.parseInt(r.substring(1)));
                        sb.append(r).append('=').append(c == null ? "?" : c.getName() + (c.isTapped() ? "(T)" : "")
                                + (c.getController() == me ? "" : "(opp)")).append(' ');
                    }
                    ForcedWinSolver.receipt("FW_ENGINE   trigger " + sa.getHostCard().getName() + " candidates " + sb);
                }
                final String forced = chain.isEmpty() ? null : chain.get(0); // a single ref: the whole string, as before
                final int fl = forced == null ? -1 : forced.indexOf("+F");
                final String ref = fl < 0 ? forced : forced.substring(0, fl);
                if (forced != null && LookaheadSearch.applyTarget(slot, ref, g) && sa.isTargetNumberValid()) {
                    forcedHost = sa.getHostCard();
                    forge.ai.ComputerUtil.playStack(sa, me, g);
                    if (fl >= 0) {
                        // solver-gaps-1104: float the target source's mana now, with the trigger on the stack
                        final SpellAbility m = ChooseACard.floatSa(g, me, Integer.parseInt(ref.substring(1)),
                                Integer.parseInt(forced.substring(fl + 2)));
                        if (m == null || !forge.ai.ComputerUtil.handlePlayingSpellAbility(me, m, null)) {
                            floatFailed = true;
                        }
                    }
                    continue;
                }
                rest.add(sa);
            }
            return rest;
        }

        /**
         * solver-gaps-1104: the trigger's target classes, mana valued. Cards equal by controller, name and tapped state
         * are one class (the same outcome), represented by the first. Order: our tapped permanents with a non-mana tap
         * ability (re-enabling an engine); for an untap effect our untapped mana sources with their mana floated first,
         * one class per colour our cards need that the source makes (else its first colour); our tapped mana sources;
         * the opponent's permanents; our others. At most {@link #cap}. Engine primitives only (mana abilities, the
         * trigger's effect kind, tapped state, mana costs): no card is named.
         */
        List<String> wideCandidates(Game g, Player me, SpellAbility sa, SpellAbility slot) {
            return wideCandidates(g, me, sa, slot, false);
        }

        /**
         * sdcc-loops-1111: {@code ownOnly} (the chained trigger's candidates): only the classes that re-enable something of
         * ours (a tapped permanent with a tap ability, a mana source to float or untap); the opponent's permanents and
         * our others stay Forge AI's choice.
         */
        List<String> wideCandidates(Game g, Player me, SpellAbility sa, SpellAbility slot, boolean ownOnly) {
            final boolean untap = untaps(sa);
            int needed = 0;
            for (ZoneType z : new ZoneType[] {ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command}) {
                for (Card c : me.getCardsIn(z)) {
                    for (forge.card.mana.ManaCostShard sh : c.getManaCost()) {
                        for (int i = 0; i < 5; i++) {
                            if (sh.isColor(ForcedWinModel.FORGE_COLOR[i])) {
                                needed |= 1 << i;
                            }
                        }
                    }
                }
            }
            final List<String> engine = new ArrayList<>(), floatUntapped = new ArrayList<>(), tappedMana = new ArrayList<>(),
                    theirs = new ArrayList<>(), others = new ArrayList<>();
            final Set<String> classes = new HashSet<>();
            for (Card c : g.getCardsIn(ZoneType.Battlefield)) {
                if (!slot.canTarget(c)) {
                    continue;
                }
                final String ref = "C" + c.getId();
                final boolean mine = c.getController() == me;
                final String cls = (mine ? "me|" : "op|") + c.getName() + "|" + c.isTapped() + "|" + c.isSick();
                if (!classes.add(cls)) {
                    continue;
                }
                final int makes = mine ? manaMask(c, me) : 0;
                if (mine && c.isTapped() && hasTapAbility(c)) {
                    engine.add(ref);
                } else if (mine && !c.isTapped() && untap && makes != 0) {
                    boolean any = false;
                    for (int i = 0; i < 6; i++) {
                        if ((makes & needed & (1 << i)) != 0) {
                            floatUntapped.add(ref + "+F" + i);
                            any = true;
                        }
                    }
                    if (!any) {
                        floatUntapped.add(ref + "+F" + Integer.numberOfTrailingZeros(makes));
                    }
                    others.add(ref);
                } else if (mine && c.isTapped() && makes != 0) {
                    tappedMana.add(ref);
                } else if (mine) {
                    others.add(ref);
                } else {
                    theirs.add(ref);
                }
            }
            final List<String> all = new ArrayList<>(engine);
            all.addAll(floatUntapped);
            all.addAll(tappedMana);
            if (!ownOnly) {
                all.addAll(theirs);
                all.addAll(others);
            }
            return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
        }

        /** Whether the trigger can untap its target (an untap, or a tap-or-untap choice). */
        private static boolean untaps(SpellAbility sa) {
            for (SpellAbility x = sa; x != null; x = x.getSubAbility()) {
                if (x.getApi() == forge.game.ability.ApiType.Untap || x.getApi() == forge.game.ability.ApiType.TapOrUntap) {
                    return true;
                }
            }
            return false;
        }

        /** The colours (bit i = ForcedWinModel colour i, 5 = colourless) a permanent's tap-only mana abilities make. */
        private static int manaMask(Card c, Player me) {
            int mask = 0;
            for (SpellAbility ma : c.getManaAbilities()) {
                if (ma.getPayCosts() == null || !ma.getPayCosts().hasTapCost() || ma.getPayCosts().getCostParts().size() != 1) {
                    continue;
                }
                for (int col = 0; col < 6; col++) {
                    if (ma.canProduce(ForcedWinModel.SHORT[col])) {
                        mask |= 1 << col;
                    }
                }
            }
            return mask;
        }

        private static boolean hasTapAbility(Card c) {
            for (SpellAbility sa : c.getSpellAbilities()) {
                if (sa.isActivatedAbility() && !sa.isManaAbility() && sa.getPayCosts() != null && sa.getPayCosts().hasTapCost()) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * The first choice of one of our own cards our ability makes in a step's window (a tutor, Natural Order; since
     * solver-gaps-1015 also a card from our hand or graveyard: Show and Tell, Sneak Attack): the distinct names offered are
     * recorded, highest mana value first (the big payoffs), and a forced pick is taken by name.
     */
    static final class LibraryPicks {
        final String forced;
        boolean seen;
        List<String> candidates = List.of();
        /** sdcc-order-1111 (read by engineFocus only): the recorded choice was offered cards of our library (a search). */
        boolean fromLibrary;

        LibraryPicks(String forced) {
            this.forced = forced;
        }

        Card pick(Player me, List<ZoneType> origin, SpellAbility sa, forge.game.card.CardCollection fetchList, Player decider) {
            // solver-gaps-1015: any of our own zones (a creature put from our hand by Show and Tell or Sneak Attack, a
            // card returned from our graveyard), not only our library
            if (seen || decider != me || origin == null || !(origin.contains(ZoneType.Library) || origin.contains(ZoneType.Hand)
                    || origin.contains(ZoneType.Graveyard)) || sa == null
                    || sa.getActivatingPlayer() != me || fetchList == null || fetchList.isEmpty()
                    || fetchList.stream().anyMatch(c -> c.getOwner() != me)) {
                return null;
            }
            seen = true;
            fromLibrary = origin.contains(ZoneType.Library);
            final List<Card> sorted = new ArrayList<>(fetchList);
            sorted.sort((x, y) -> x.getCMC() != y.getCMC() ? Integer.compare(y.getCMC(), x.getCMC())
                    : Integer.compare(x.getId(), y.getId()));
            final List<String> names = new ArrayList<>();
            for (Card c : sorted) {
                if (!names.contains(c.getName())) {
                    names.add(c.getName());
                }
            }
            candidates = names;
            if (forced != null) {
                for (Card c : sorted) {
                    if (c.getName().equals(forced)) {
                        return c;
                    }
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ applying a move

    static final class Applied {
        boolean won;
        Node child;
        String key;
        String why = "";
        List<String> triggerCandidates = List.of();
        List<String> pickCandidates = List.of();
        /**
         * sdcc-loopclose-1119 (loopCloseFirst; null = off or none): the trigger variant aimed at the move's own host (a
         * candidate), and whether such a variant was refused as harmful.
         */
        String closeRef;
        boolean closeHarm;
        /** sdcc-order-1111 (read by engineFocus only): the move's first own-card choice was a search of our library. */
        boolean pickLibrary;
        /** sdcc-loops-1111 (loopCredit): the targets of the trigger after the forced ones; an optional trigger declined. */
        List<String> nextTriggerCandidates = List.of();
        boolean declined;
        /** labeller-v2 (a): the move's choice points (null = v1). */
        ForcedWinChoices.Recorder rec;
    }

    static final boolean TRACE = Boolean.getBoolean("forge.ai.forcedWin.engineTrace");
    private String lastError;

    private Applied apply(Node node, Step mv) {
        return apply(node, mv, false);
    }

    /** {@code inPlace} (unified-search-1106): play the move on the node's own game, which the caller gives up. */
    private Applied apply(Node node, Step mv, boolean inPlace) {
        final long dS0 = st.steps, dC0 = st.cards;
        final Applied out = apply0(node, mv, inPlace);
        if (DIAG != null) {
            final int aid = ++diagAids;
            String res, xk = "", ck = "";
            int dupX = -1, dupC = -1;
            if (out == null) {
                res = "error:" + lastError;
            } else if (out.won) {
                res = "won";
            } else if (out.child == null) {
                res = "norest:" + out.why;
            } else {
                res = "rest";
                out.child.diagAid = aid;
                xk = Integer.toHexString(java.util.Objects.hashCode(out.key)) + (out.child.turn != node.turn ? "t" : "");
                try {
                    ck = Integer.toHexString((coarseKey(out.child.g, out.child.me) + (lim.modeChoice ? stackModes(out.child.g) : "")
                            + bodies(out.child.g)).hashCode());
                } catch (RuntimeException ex) {
                    ck = "?";
                }
                dupX = diagExact.getOrDefault(diagPass + xk, -1);
                diagExact.putIfAbsent(diagPass + xk, aid);
                dupC = diagCoarse.getOrDefault(diagPass + ck, -1);
                diagCoarse.putIfAbsent(diagPass + ck, aid);
            }
            diag("{\"e\":\"A\",\"sid\":" + diagSid + ",\"aid\":" + aid + ",\"from\":" + node.diagAid + ",\"pass\":"
                    + diagPass + ",\"mv\":" + jq(mv) + ",\"kind\":" + jq(mv.kind) + ",\"isPass\":" + mv.pass
                    + ",\"cac\":" + (mv.cac != null) + ",\"pay\":" + (mv.payFloats != null) + ",\"pick\":"
                    + (mv.pickName != null) + ",\"trig\":" + (mv.triggerRef != null) + ",\"x\":" + (mv.xValue >= 0)
                    + ",\"steps\":" + (st.steps - dS0) + ",\"cards\":" + (st.cards - dC0) + ",\"res\":" + jq(res)
                    + ",\"xk\":" + jq(xk) + ",\"ck\":" + jq(ck) + ",\"dupX\":" + dupX + ",\"dupC\":" + dupC + "}");
        }
        return out;
    }

    private Applied apply0(Node node, Step mv, boolean inPlace) {
        final Random prev = MyRandom.getThreadRandom();
        MyRandom.setThreadRandom(new PlayoutKeys.TrackedRandom(LookaheadSearch.mix(seed, st.copies)));
        final MoveAi[] held = new MoveAi[1];
        try {
            forge.util.IdScope.install(cloneScope(node.ids));
            final Game g;
            final Player me;
            if (inPlace) {
                g = node.g;
                me = node.me;
            } else {
                final GameCopier copier = new GameCopier(node.g, true);
                copier.setStaleStatics(lim.staleStatics); // unified-search-1106
                copier.setStalePlayerStatics(lim.stalePlayerStatics); // house p7
                copier.setTurnLimits(lim.turnLimits); // engine-reach-1107
                copier.setCopyPending(GameCopier.SOLVER_COPY_PENDING); // gamecopier-fidelity-1030
                copier.setPendingStrict(true); // review #156 S2: a copy with a gap fails this node / world
                copier.setCopyFidelity(1); // storm count, per-turn records
                copier.setOffBattlefieldLimits(lim.offBattlefieldLimits); // house p12
                copier.setHistoryLki(lim.historyLki); // house p13
                copier.setCopyBackFace(lim.copyBackFace); // house p15
                copier.setCopyDungeon(lim.copyDungeon); // sdcc-copycast-1114
                copier.setStackAbilityCopies(lim.stackAbilityCopies); // house p16
                copier.setStackHistory(lim.stackHistory); // house p17
                copyStackIf(copier, node.g, lim.stack); // R3-5
                g = copier.makeCopy();
                me = (Player) copier.find(node.me);
                st.copies++;
            }
            final int copyCards = cardCount(g);
            if (!inPlace) {
                st.cards += copyCards; // unified-search-1106: a move played in place copies nothing
            }
            final MoveAi ai = new MoveAi(g, me, me.getController().getLobbyPlayer(), mv, node.turn);
            if (lim.anyWindow && !(g.getPhaseHandler().isPlayerTurn(me) && (g.getPhaseHandler().is(PhaseType.MAIN1)
                    || g.getPhaseHandler().is(PhaseType.MAIN2)))) {
                ai.restPhase = g.getPhaseHandler().getPhase(); // R2-4 (c): rest again in the root's window
            }
            if (lim.stack && !g.getStack().isEmpty()) {
                ai.restPhase = g.getPhaseHandler().getPhase(); // R3-5: a response: rest in the root's turn and phase
                ai.restOnTheirs = true;
            }
            if (lim.cac) {
                ai.rec = new ForcedWinChoices.Recorder(mv.cac, lim.cacCap); // labeller-v2 (a)
            }
            ai.lim = lim;
            ai.triggers.deep = lim.loopCredit; // sdcc-loops-1111
            if (lim.loopCloseFirst && mv.triggerRef == null && mv.hostId > 0) {
                // sdcc-loopclose-1119: the move's host, untapped before the move (the move may tap it)
                final Card h = g.findById(mv.hostId);
                if (h != null && h.isInPlay() && !h.isTapped() && h.getController() == me) {
                    ai.triggers.closeHost = mv.hostId;
                }
            }
            if (lim.triggerTargets) {
                ai.triggers.wide = true; // solver-gaps-1104
                ai.triggers.cap = lim.triggerVariants;
            }
            if (lim.costChoice) {
                // R3-4 (b): the cost cards of the move's abilities branch too (E2's CacHook.costCards point)
                if (ai.rec == null) {
                    ai.rec = new ForcedWinChoices.Recorder(mv.cac, lim.cacCap);
                    ai.rec.costOnly = true;
                }
                ai.setCacHook(ai.costHook());
            }
            if (lim.modeChoice && ai.rec == null) {
                // owner-misplays-1113: only the kinds with their own switch record (MODE here; COST with costChoice)
                ai.rec = new ForcedWinChoices.Recorder(mv.cac, lim.cacCap);
                ai.rec.costOnly = true;
            }
            // solver-gaps-1015: every step of the move, combat declarations included, is bounded by the wall
            // (bvw-step1-build-1024: none with budget=counter: no wall and no deadline, so per-move maxSteps bounds it)
            final long wall = lim.wall != 0 ? lim.wall : deadline == Long.MAX_VALUE ? 0L : deadline;
            ai.bounded(wall).callLimited(lim.callLimit);
            held[0] = ai;
            me.dangerouslySetController(ai);
            for (Player o : g.getPlayers()) {
                if (o != me) {
                    o.dangerouslySetController(new GuardedAi(g, o, o.getController().getLobbyPlayer()).bounded(wall)
                            .callLimited(lim.callLimit));
                }
            }
            final PhaseHandler ph = g.getPhaseHandler();
            LookaheadSearch.givePriority(ph, me);
            int steps = 0;
            final int lastTurn = mv.pass ? node.turn + 2 : node.turn;
            while (!g.isGameOver() && !ai.rest && !ai.failed && ph.getTurn() <= lastTurn && steps < lim.maxSteps) {
                checkWall(wall, "engine step");
                ph.mainLoopStep();
                steps++;
                st.steps++;
            }
            final Applied a = new Applied();
            a.triggerCandidates = ai.triggers.candidates;
            a.closeRef = ai.triggers.closeRef; // sdcc-loopclose-1119 (off: null)
            a.closeHarm = ai.triggers.closeHarm;
            a.nextTriggerCandidates = ai.triggers.nextCandidates;
            a.declined = ai.triggers.declined;
            a.pickCandidates = ai.picks.candidates;
            a.pickLibrary = ai.picks.fromLibrary;
            a.rec = ai.rec;
            a.won = me.hasWon() || me.getOpponents().stream().anyMatch(Player::hasLost);
            if (ai.triggers.floatFailed && !a.won) {
                a.why = "failed"; // solver-gaps-1104: a forced float in response that could not be played
                return a;
            }
            if (a.won || !ai.rest || g.isGameOver()) {
                a.why = ai.failed ? "failed" : g.isGameOver() ? "over" : ph.getTurn() > lastTurn ? "turn" : "steps" + steps;
                return a;
            }
            final Node child = new Node();
            child.g = g;
            child.cards = copyCards;
            child.me = me;
            if (ai.snapshot != null) {
                // R3-5: rested at our priority with the opponent's item on the stack: the node is the copy taken there
                // (our pass that followed would resolve it), a fresh copy as the root is
                child.g = ai.snapshot;
                child.me = ai.snapshotMe;
                child.cards = cardCount(child.g); // review #154-6: the snapshot's own size and key
                st.copies++;
                st.cards += child.cards;
            }
            child.turn = ph.getTurn();
            child.ids = cloneScope(forge.util.IdScope.capture());
            a.child = child;
            a.key = PlayoutKeys.stateKey(child.g);
            return a;
        } catch (OutOfBudget | forge.ai.AiWork.Exhausted ex) {
            // the move did not finish by the wall (or the rules refused its attack twice, or rollout-budget-1101: the
            // decision's Forge AI work cap is spent): dropped
            st.cut++;
            lastError = String.valueOf(ex);
            ForcedWinSolver.receipt("FORCED_WIN engine cut move=" + mv + " " + ex.getMessage());
            return null;
        } catch (RuntimeException | StackOverflowError ex) {
            lastError = String.valueOf(ex);
            st.moveErrors++; // unified-search-1106 (report only)
            st.lastMoveError = lastError.length() > 80 ? lastError.substring(0, 80) : lastError;
            if (TRACE) {
                ex.printStackTrace();
            }
            return null;
        } finally {
            if (held[0] != null) {
                st.refusedAttacks += held[0].refusedAttacks();
            }
            MyRandom.setThreadRandom(prev);
        }
    }

    /** Our seat while one move is played: the move, then pass until our next main-phase priority with an empty stack. */
    static final class MoveAi extends GuardedAi {
        final Step move;
        boolean acted, rest, failed, attacking;
        final TriggerTargets triggers;
        final LibraryPicks picks;

        final int fromTurn;
        /** R2-4 (c): the root's phase when it is not our main phase (null = rest only at our main phase). */
        PhaseType restPhase;
        /** R3-5: also rest at our priority in the root's window when the top of the stack is not ours (a response). */
        boolean restOnTheirs;
        /** R3-5: the copy taken at that rest (null = none). */
        Game snapshot;
        Player snapshotMe;

        /** R3-4 (b): the search's limits (engineCostChoice's trigger kind reads them). */
        Limits lim = new Limits();

        MoveAi(Game g, Player p, forge.LobbyPlayer lp, Step move, int fromTurn) {
            super(g, p, lp);
            this.move = move;
            this.fromTurn = fromTurn;
            this.triggers = new TriggerTargets(move.triggerRef);
            this.picks = new LibraryPicks(move.pickName);
        }

        /** labeller-v2 (a): the move's choice points (null = v1: only the first own-zone pick, by {@link #picks}). */
        ForcedWinChoices.Recorder rec;
        /** labeller-v2 (e): the payment floats played so far (the move's recorded sources, before its action). */
        int floated;

        /** labeller-v2 (a)'s kinds record (a recorder that is not COST-only, R3-4 b). */
        private boolean recAll() {
            return rec != null && !rec.costOnly;
        }

        /**
         * R3-4 (b): the move's cost cards as a COST choice point: a forced token's cards, else Forge AI's, recorded with
         * every other distinct multiset of names as candidates.
         */
        forge.ai.CacHook costHook() {
            return new forge.ai.CacHook() {
                @Override
                public forge.game.card.CardCollectionView costCards(forge.ai.PlayerControllerAi c, SpellAbility sa,
                        String part, forge.game.card.CardCollectionView valid, int amount,
                        forge.game.card.CardCollectionView def) {
                    if (rec == null || c != MoveAi.this || valid == null || valid.size() <= amount || amount < 1) {
                        return def;
                    }
                    final String t = rec.at(ForcedWinChoices.COST);
                    if (t != null) {
                        final forge.game.card.CardCollection r = ForcedWinChoices.applyCost(t, valid, amount);
                        if (r != null) {
                            rec.played(t);
                            return r;
                        }
                        rec.miss = true;
                    }
                    final String dt = ForcedWinChoices.costTok(def);
                    if (rec.forcedPoint()) {
                        rec.played(dt);
                    } else {
                        rec.free(ForcedWinChoices.costs(valid, amount, def, rec.cap), dt);
                    }
                    return def;
                }
            };
        }

        /** owner-misplays-1113 (modeChoice): our modal spell's modes are a choice point: forced, or Forge AI's and recorded. */
        @Override
        public List<forge.game.spellability.AbilitySub> chooseModeForAbility(SpellAbility sa,
                List<forge.game.spellability.AbilitySub> possible, int min, int num, boolean allowRepeat) {
            if (rec == null || !lim.modeChoice || allowRepeat || possible == null || possible.size() < 2 || sa == null
                    || sa.getActivatingPlayer() != getPlayer()) {
                return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
            }
            final String t = rec.at(ForcedWinChoices.MODE);
            if (t != null) {
                final List<forge.game.spellability.AbilitySub> r = ForcedWinChoices.applyMode(t, possible, min, num);
                if (r != null) {
                    rec.played(t);
                    targetLineModes(r);
                    return r;
                }
                rec.miss = true;
            }
            final List<forge.game.spellability.AbilitySub> def = super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
            if (def == null || def.isEmpty()) {
                return def;
            }
            final String dt = ForcedWinChoices.modeTok(def, possible);
            if (rec.forcedPoint()) {
                rec.played(dt);
            } else {
                rec.free(ForcedWinChoices.modes(possible.size(), min, num, dt, rec.cap), dt);
            }
            return def;
        }

        /** An own-zone pick of ours (LibraryPicks' scope, every pick of the move, not only the first). */
        static boolean ownPick(Player me, List<ZoneType> origin, SpellAbility sa,
                forge.game.card.CardCollectionView fetchList, Player decider) {
            return decider == me && origin != null && (origin.contains(ZoneType.Library) || origin.contains(ZoneType.Hand)
                    || origin.contains(ZoneType.Graveyard)) && sa != null && sa.getActivatingPlayer() == me
                    && fetchList != null && !fetchList.isEmpty() && fetchList.stream().allMatch(c -> c.getOwner() == me);
        }

        @Override
        public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
                forge.game.card.CardCollection fetchList, forge.game.player.DelayedReveal delayedReveal, String selectPrompt,
                boolean isOptional, Player decider) {
            if (recAll()) {
                if (!ownPick(getPlayer(), origin, sa, fetchList, decider)) {
                    return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                            selectPrompt, isOptional, decider);
                }
                final String t = rec.at(ForcedWinChoices.PICK);
                if (t != null) {
                    final Card[] r = ForcedWinChoices.applyPick(t, fetchList);
                    if (r != null && (r[0] != null || isOptional)) {
                        rec.played(t);
                        return r[0];
                    }
                    rec.miss = true;
                }
                final Card def = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                        selectPrompt, isOptional, decider);
                if (rec.forcedPoint()) {
                    rec.played(ForcedWinChoices.pickTok(def));
                } else {
                    rec.free(ForcedWinChoices.picks(fetchList, isOptional, def, rec.cap), ForcedWinChoices.pickTok(def));
                }
                return def;
            }
            final Card c = picks.pick(getPlayer(), origin, sa, fetchList, decider);
            return c != null ? c : super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal,
                    selectPrompt, isOptional, decider);
        }

        @Override
        public org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection>
                arrangeForScry(forge.game.card.CardCollection topN) {
            return !recAll() || topN == null || topN.isEmpty() ? super.arrangeForScry(topN)
                    : arrange(ForcedWinChoices.SCRY, topN);
        }

        @Override
        public org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection>
                arrangeForSurveil(forge.game.card.CardCollection topN) {
            return !recAll() || topN == null || topN.isEmpty() ? super.arrangeForSurveil(topN)
                    : arrange(ForcedWinChoices.SURV, topN);
        }

        private org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection>
                arrange(String kind, forge.game.card.CardCollection topN) {
            final String t = rec.at(kind);
            if (t != null) {
                final org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection> r
                        = ForcedWinChoices.applyArr(t, topN);
                if (r != null) {
                    rec.played(t);
                    return r;
                }
                rec.miss = true;
            }
            final org.apache.commons.lang3.tuple.ImmutablePair<forge.game.card.CardCollection, forge.game.card.CardCollection> def
                    = kind.equals(ForcedWinChoices.SCRY) ? super.arrangeForScry(topN) : super.arrangeForSurveil(topN);
            final String dt = ForcedWinChoices.arrTok(kind, def.getLeft(), def.getRight());
            if (rec.forcedPoint()) {
                rec.played(dt);
            } else {
                rec.free(ForcedWinChoices.arrangements(kind, topN, def, rec.cap), dt);
            }
            return def;
        }

        @Override
        public forge.game.card.CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa,
                forge.game.card.CardCollection validCards, int min, int max,
                forge.game.card.CardCollectionView visibleToChooser) {
            if (!recAll() || p != getPlayer() || min != max || min < 1 || validCards == null || validCards.size() <= min) {
                return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, visibleToChooser);
            }
            final String t = rec.at(ForcedWinChoices.DISC);
            if (t != null) {
                final forge.game.card.CardCollection r = ForcedWinChoices.applyDisc(t, validCards, min, max);
                if (r != null) {
                    rec.played(t);
                    return r;
                }
                rec.miss = true;
            }
            final forge.game.card.CardCollection def = super.chooseCardsToDiscardFrom(p, sa, validCards, min, max,
                    visibleToChooser);
            if (def == null) {
                return null;
            }
            final String dt = ForcedWinChoices.discTok(def);
            if (rec.forcedPoint()) {
                rec.played(dt);
            } else {
                rec.free(ForcedWinChoices.discards(validCards, min, def, rec.cap), dt);
            }
            return def;
        }

        @Override
        public forge.game.card.CardCollectionView orderMoveToZoneList(forge.game.card.CardCollectionView cards,
                ZoneType destinationZone, SpellAbility source) {
            if (!recAll() || destinationZone != ZoneType.Library || cards == null || cards.size() < 2
                    || !cards.stream().allMatch(c -> c.getOwner() == getPlayer())) {
                return super.orderMoveToZoneList(cards, destinationZone, source);
            }
            final String t = rec.at(ForcedWinChoices.ORDER);
            if (t != null) {
                final forge.game.card.CardCollectionView r = ForcedWinChoices.applyOrder(t, cards);
                if (r != null) {
                    rec.played(t);
                    return r;
                }
                rec.miss = true;
            }
            final forge.game.card.CardCollectionView def = super.orderMoveToZoneList(cards, destinationZone, source);
            final String dt = ForcedWinChoices.orderTok(def);
            if (rec.forcedPoint()) {
                rec.played(dt);
            } else {
                rec.free(ForcedWinChoices.orders(cards, def, rec.cap), dt);
            }
            return def;
        }

        @Override
        public boolean confirmAction(SpellAbility sa, forge.game.player.PlayerActionConfirmMode mode, String message,
                List<String> options, Card cardToShow, java.util.Map<String, Object> params) {
            if (!recAll() || message == null || !message.toLowerCase().contains("shuffle")) {
                return super.confirmAction(sa, mode, message, options, cardToShow, params);
            }
            final String t = rec.at(ForcedWinChoices.SHUF);
            if (t != null) {
                rec.played(t);
                return ForcedWinChoices.applyShuf(t);
            }
            final boolean def = super.confirmAction(sa, mode, message, options, cardToShow, params);
            if (rec.forcedPoint()) {
                rec.played(ForcedWinChoices.shufTok(def));
            } else {
                rec.free(ForcedWinChoices.shuffles(def), ForcedWinChoices.shufTok(def));
            }
            return def;
        }

        @Override
        public void orderAndPlaySimultaneousSa(List<SpellAbility> abilities) {
            super.orderAndPlaySimultaneousSa(triggers.apply(getGame(), getPlayer(), abilities));
        }

        @Override
        public boolean confirmTrigger(forge.game.trigger.WrappedAbility wrapper) {
            if (triggers.confirms(wrapper)) {
                return true;
            }
            if (lim.loopCredit && TriggerTargets.ownOptional(wrapper, getPlayer())) {
                // sdcc-loops-1111: our optional trigger: yes when the move says so; Forge AI's no is recorded (a variant)
                if (triggers.yes) {
                    return true;
                }
                if (!(rec != null && lim.costChoice)) {
                    final boolean def = super.confirmTrigger(wrapper);
                    triggers.declined |= !def;
                    if (TRACE) {
                        ForcedWinSolver.receipt("FW_ENGINE   optional trigger " + wrapper.getHostCard().getName() + " ai=" + def);
                    }
                    return def;
                }
            }
            if (rec != null && lim.costChoice && wrapper != null && wrapper.getHostCard() != null) {
                // R3-4 (b), engineCostChoice: our optional trigger ("you may") is a choice point: Forge AI's answer and
                // the other one
                final String host = ForcedWinChoices.trigHost(wrapper);
                final String t = rec.at(ForcedWinChoices.TRIG);
                if (t != null && t.startsWith(ForcedWinChoices.TRIG + ":" + host + "=")) {
                    rec.played(t);
                    return t.endsWith("=y");
                }
                if (t != null) {
                    rec.miss = true;
                }
                final boolean def = super.confirmTrigger(wrapper);
                final String dt = ForcedWinChoices.trigTok(host, def);
                if (rec.forcedPoint()) {
                    rec.played(dt);
                } else {
                    rec.free(List.of(dt, ForcedWinChoices.trigTok(host, !def)), dt);
                }
                return def;
            }
            return super.confirmTrigger(wrapper);
        }

        /** Tap or untap: the rules' default (untap our own, tap theirs) instead of Forge AI's "always tap". */
        @Override
        public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kind, Boolean defaultVal) {
            if (kind == BinaryChoiceType.TapOrUntap && defaultVal != null) {
                return defaultVal;
            }
            return super.chooseBinary(sa, question, kind, defaultVal);
        }

        @Override
        public List<SpellAbility> chooseSpellAbilityToPlay() {
            final Game g = getGame();
            if (!acted && move.payFloats != null && floated < move.payFloats.size()) {
                // labeller-v2 (e): the move's recorded sources float first; Forge AI then pays from the pool
                final SpellAbility fa = ForcedWinSolver.Follower.locate(g, getPlayer(), move.payFloats.get(floated++));
                if (fa == null) {
                    failed = true;
                    acted = true;
                    return null;
                }
                return capped(List.of(fa));
            }
            if (!acted) {
                acted = true;
                if (move.pass) {
                    return null;
                }
                if (move.kind == AbilKind.ATTACK) {
                    attacking = true;
                    return null;
                }
                final SpellAbility sa = ForcedWinSolver.Follower.locate(g, getPlayer(), move);
                if (sa == null) {
                    failed = true;
                    return null;
                }
                return capped(List.of(sa));
            }
            final PhaseHandler ph = g.getPhaseHandler();
            if (TRACE && restOnTheirs) {
                ForcedWinSolver.receipt("FW_ENGINE     moveai t" + ph.getTurn() + " " + ph.getPhase() + " stack=" + g.getStack().size()
                        + (g.getStack().isEmpty() ? "" : " top=" + g.getStack().peek().getActivatingPlayer()));
            }
            if (move.toEnd) {
                // solver-gaps-1104 (PASS_END): rest only at our priority in the opponent's end step after this turn
                if (g.getStack().isEmpty() && !ph.isPlayerTurn(getPlayer()) && ph.is(PhaseType.END_OF_TURN)
                        && ph.getTurn() > fromTurn) {
                    rest = true;
                }
            } else if (g.getStack().isEmpty() && ph.isPlayerTurn(getPlayer())
                    && (ph.is(PhaseType.MAIN1) || ph.is(PhaseType.MAIN2))
                    && (!move.pass || ph.getTurn() > fromTurn && ph.is(PhaseType.MAIN1))) {
                rest = true;
            } else if (restPhase != null && !move.pass && g.getStack().isEmpty() && ph.getTurn() == fromTurn
                    && ph.is(restPhase)) {
                rest = true; // R2-4 (c): our priority again in the root's window, the stack empty
            } else if (restOnTheirs && !move.pass && !g.getStack().isEmpty() && ph.getTurn() == fromTurn && ph.is(restPhase)
                    && g.getStack().peek().getActivatingPlayer() != getPlayer()) {
                // R3-5: our priority again in the root's window, the opponent's item on top: the node is a copy taken
                // here, before this pass lets their item resolve (review #154-2: a stack GameCopier cannot copy
                // faithfully drops the move instead of resting on a copy that lost their item)
                if (GameCopier.stackUnsupported(g) != null) {
                    failed = true;
                    return null;
                }
                final GameCopier rc = new GameCopier(g, true);
                rc.setCopyFidelity(1);
                rc.setCopyPending(GameCopier.SOLVER_COPY_PENDING); // gamecopier-fidelity-1030
                rc.setPendingStrict(true); // review #156 S2
                copyStackIf(rc, g, true);
                try {
                    snapshot = rc.makeCopy();
                } catch (IllegalStateException e) {
                    failed = true; // review #156 S2: a pending object the copy cannot carry drops the move
                    return null;
                }
                snapshotMe = (Player) rc.find(getPlayer());
                rest = true;
            }
            return null;
        }

        /** "Attack with everything" (if the rules refuse it, the guard hands the declaration to Forge AI). */
        @Override
        void declareFirst(Player attacker, Combat combat) {
            if (attacking) {
                for (Card c : attacker.getCreaturesInPlay()) {
                    for (Player o : attacker.getOpponents()) {
                        if (CombatUtil.canAttack(c, o)) {
                            combat.addAttacker(c, o);
                            break;
                        }
                    }
                }
                return;
            }
            super.declareFirst(attacker, combat);
        }
    }
}
