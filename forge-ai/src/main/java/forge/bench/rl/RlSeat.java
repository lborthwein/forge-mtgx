package forge.bench.rl;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.bench.BenchSession;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * The RL seat (lanes rl-r0-b1-1005, rl-r0-b4-1006): a {@link BenchSession.LocalAnswerer} for the bridged seats of ONE
 * game, which turns every ask of families 1-24 into a DECIDE frame (record mode: a RECORD frame with Forge's answer).
 *
 * <ul>
 *   <li><b>Trivial asks</b> (a pass-only priority menu, or exactly one legal answer) are answered here, counted in
 *       the census, and never sent (§2.3).</li>
 *   <li>Asks over the caps ({@code C > C_MAX}; {@code S > S_MAX}) are delegated to Forge and counted
 *       ({@code forge_decided["capC:<family>"]}).</li>
 *   <li><b>Environment rules</b> (as RlSimBench): after {@code capActions} non-pass priority actions by one player in
 *       one turn the seat passes ({@code cap_hits}); a game is void after {@code maxDecisions} sent decisions.</li>
 *   <li><b>Refusals:</b> when the bridge (or {@code CombatUtil}) refuses a decoded answer, Forge decides; the dec_idx
 *       goes into {@code overridden} (GAME_END and the tape), counted per family in {@code census.refused}.</li>
 *   <li><b>Search changes</b> (sdcc-solver-loop-1111): a decision whose answer an attached search changed away from the
 *       policy's own is in {@code overridden} too ({@link #searchOverridden}); nothing changes without a search.</li>
 *   <li><b>Record mode:</b> the seat delegates EVERY ask, so the game is Forge Default's own; at each non-trivial
 *       Phase A ask it builds the DECIDE layout, and when the bridge echoes Forge's answer it maps the answer to
 *       candidate steps and sends a RECORD frame. A priority echo also yields one TARGETS row per targeting ability of
 *       the spell Forge chose (Forge's AI targets inside canPlayAI and is never asked). Unmappable answers are counted
 *       {@code census.map_failed[family]} and not sent.</li>
 * </ul>
 */
public final class RlSeat implements BenchSession.LocalAnswerer {

    /** The server side of one game thread's connection. */
    public interface Endpoint {
        RlWire.Decision decide(byte[] decidePayload) throws IOException;

        void record(byte[] recordPayload) throws IOException;

        /**
         * Lane search-bones-1015 (S-b proposals): a sampled answer to this frame (the play-out seat's recorder asks it
         * only at the asks {@link #sampleIf} selects). The default is the greedy decision.
         */
        default RlWire.Decision decideSampled(byte[] decidePayload, RlWire.Decide frame) throws IOException {
            return decide(decidePayload);
        }
    }

    public enum Role { RL, RECORD, FORGE }

    /** Run-level knobs. */
    public static final class Config {
        public String mode = "train";
        public int capActions = 40;
        public int maxDecisions = 3000;
        /**
         * Live play (lane forge-live-fixes-1012; 0 = off, the default, and then nothing changes): the "Cancel Search?"
         * loop guard's K ({@link RlLoopGuard}). Set by the live seat ({@link RlLiveSeat.Spec#loopGuard}), the bench's main
         * seat, and (step3-playout-fixes-1028, spec key {@code playoutLoopGuard}) the search's play-out seats.
         */
        public int loopGuard = 0;
        /**
         * step3-playout-fixes-1028: the guard's one stderr line per answer (true, the default, as before); a search
         * play-out seat counts its answers instead ({@link #loopGuardHits}).
         */
        public boolean loopGuardLog = true;
    }

    /** Thrown out of the game thread's answer path never; the runner reads {@link #fatal} instead. */
    private final RlFeaturizer feat;
    private final Endpoint ep;
    private final Config cfg;
    private final long uid;
    private final String[] controllers;
    private final Role[] roles;
    private final boolean priv;
    private Game game;
    /** Live play (lane forge-live-fixes-1012): the loop guard, null unless {@link Config#loopGuard} > 0. */
    private final RlLoopGuard loopGuard;

    // ---- per-game record
    private int decIdx = 0;
    private final int[] sent = new int[2];
    public final List<JsonArray> dec = new ArrayList<>();
    public final List<Integer> overridden = new ArrayList<>();
    public final JsonArray versions = new JsonArray();
    private final String[] lastSlot = new String[2];
    private final long[] lastVersion = {-1, -1};
    public int capHits = 0;
    public String voidReason = null;
    public String fatal = null;
    public final Map<String, Integer> forgeDecidedExtra = new TreeMap<>();
    /** Answers the seat gave (sent, trivial or forced) and the bridge did not refuse, per method. */
    public final Map<String, Integer> okAnswers = new HashMap<>();
    private final Map<Integer, Census> census = new TreeMap<>();
    private final Map<Integer, Integer> mapFailed = new TreeMap<>();
    public int truncTokens = 0;
    public int unkNames = 0;
    public int synthTargets = 0;
    /** TARGETS frames sent with cand_tgt[1] = −1 (clarification C2). */
    public int srcMissing = 0;
    private final int[][] turnActs = {{-1, 0}, {-1, 0}};
    /** method → dec_idx of its latest unsettled answer (−1 = trivial / forced); two-frame asks add their second. */
    private final Map<String, Integer> lastAnswered = new HashMap<>();
    private final Map<String, Integer> lastAnswered2 = new HashMap<>();
    /** Census notes from the bridge (trigger targeting, effect casts, …) and per-origin TARGETS counts. */
    private final Map<String, Integer> notes = new TreeMap<>();
    /**
     * NAME candidates: the opponent cards the seat has seen this game, by name, first-seen order (B5's
     * RlKnowledge.opponentSeen, set by the runner). Default: the opponent cards visible to the seat now.
     */
    public java.util.function.IntFunction<List<String>> seenNames = null;
    private final Map<String, Integer> lastFamily = new HashMap<>();
    /** Record mode: frames waiting for Forge's echo. */
    private final Deque<Pending> pending = new ArrayDeque<>();
    /** Optional observer of sent frames (goldens, visibility tests). */
    public FrameListener listener;

    /**
     * S1 (lane s1-search-1007; null by default, and then nothing changes): the look-ahead over the policy's own priority
     * decisions. After the server's DECISION at a PRIORITY ask of an RL seat, the search may replace the chosen
     * candidate; the tape row and the answer carry the candidate actually played (so a tape replays without the search).
     */
    public PrioritySearch search;
    /** S1: priority decisions whose candidate the search replaced. */
    public int searchDepartures = 0;

    /**
     * sdcc-solver-loop-1111: decisions whose answer the search changed away from the policy's own (a priority departure,
     * a followed line step or an exploration deviation; a block-search or choice-scorer departure; a window's scheduled
     * answer). Their dec_idx are also in {@link #overridden}, as a plan hook's handed-over priority is, so a learner
     * never trains the played answer as the policy's choice (the server's row holds the policy's own steps and log-prob).
     * Always 0 without a search.
     */
    public int searchOverridden = 0;

    private void searchOverride(final int decIdx) {
        if (overridden.isEmpty() || overridden.get(overridden.size() - 1) != decIdx) {
            overridden.add(decIdx);
            searchOverridden++;
        }
    }

    // ---- sdcc-imit-1111: imitation labels (only with a search whose spec sets {@code imit}; else nothing changes)
    /**
     * The generic kind of search component that chose a played answer (never a card or a rule): a proven line's step
     * played by the plan hook; the priority look-ahead (a departure or a followed plan step); the choice scorer (a card
     * menu, a pile); the block search; a mulligan evaluator; an exploration deviation (random); a choice window's
     * scheduled answer. A learner imitates the first five at most (mtgx appo: learner.imit); refusals, guard vetoes and
     * delegations carry no label.
     */
    public static final int IMIT_LINE = 1, IMIT_SEARCH = 2, IMIT_CHOICE = 3, IMIT_BLOCK = 4, IMIT_MULL = 5,
            IMIT_EXPLORE = 6, IMIT_WINDOW = 7;
    /**
     * sdcc-imit2-1111: a choice ask inside a followed line (a card pick, a pile or an order, targets, a confirm, the
     * line's attack, a cost's cards), answered by the plan hook or, as in the copies that verified the line, by Forge AI.
     */
    public static final int IMIT_LINECHOICE = 8;
    /** dec_idx → {reason, the steps played}: overridden decisions whose played answer a search component chose. */
    private final Map<Integer, Object[]> imit = new TreeMap<>();
    /** Line priorities the plan hook played that got a row of their own, and those whose answer no candidate matched. */
    public int imitHookRows = 0, imitMapFailed = 0;
    /** sdcc-imit2-1111: a followed line's choice asks (and its steps' targets) that got a row of their own. */
    public int imitChoiceRows = 0;
    /** sdcc-imit2-1111: the dec_idx of every row a followed line added (hook priorities and choice asks), in order. */
    public final List<Integer> imitAdded = new ArrayList<>();
    /** The priority just handed to the plan hook: {dec_idx, menu, the tape row, the observation} (null = none). */
    private Object[] imitHandoff;

    private boolean imitOn(final int seat) {
        final PrioritySearch s = searchFor(seat);
        return s != null && s.imit();
    }

    /** True when a search of this game labels its answers (GAME_END and the tape then carry {@code imit}). */
    public boolean imitOn() {
        return search != null && search.imit() || searchAlt != null && searchAlt.imit();
    }

    private void imitMark(final int seat, final int decIdx, final int reason, final short[] steps) {
        if (reason > 0 && imitOn(seat)) {
            imit.put(decIdx, new Object[] {reason, steps.clone()});
        }
    }

    /** {@code [[dec_idx, reason, [steps...]], ...]} in dec_idx order (see {@link #IMIT_LINE}). */
    public JsonArray imitJson() {
        final JsonArray out = new JsonArray();
        for (Map.Entry<Integer, Object[]> e : imit.entrySet()) {
            final JsonArray row = new JsonArray();
            row.add(e.getKey());
            row.add((Integer) e.getValue()[0]);
            final JsonArray st = new JsonArray();
            for (short x : (short[]) e.getValue()[1]) {
                st.add(x);
            }
            row.add(st);
            out.add(row);
        }
        return out;
    }

    @Override
    public boolean wantsHook(final Game g, final Player player) {
        if (g != game || g.isGameOver() || voidReason != null) {
            return false;
        }
        final int seat = seatOf(g, player);
        return seat >= 0 && seat < roles.length && roles[seat] == Role.RL && imitOn(seat);
    }

    /**
     * sdcc-imit2-1111: one ask of a followed line that the seat is not asked (the plan hook or Forge AI answers it),
     * as the row it becomes: the frame built before the answer, its tape row once sent.
     */
    private static final class Shadow {
        final int seat;
        final RlCandidates.Menu m;
        final RlFeaturizer.Obs obs;
        final RlWire.Decide frame;
        /** dec_idx once sent (-1 before); the tape row; the policy's own answer was not a legal row. */
        int dec = -1;
        JsonArray row;
        boolean dead;

        Shadow(final int seat, final RlCandidates.Menu m, final RlFeaturizer.Obs obs, final RlWire.Decide frame) {
            this.seat = seat;
            this.m = m;
            this.obs = obs;
            this.frame = frame;
        }
    }

    private static String imitFam(final int family) {
        return family == RlSchema.F_PRIORITY ? "prio" : "choice." + RlSchema.familyName(family);
    }

    /**
     * An ask of a followed line that the plan hook (or, for the line's choice asks, Forge AI) is about to answer without
     * asking the seat: the DECIDE frame of that ask, built before the answer (null = no row: a family the seat does not
     * answer, a trivial, unposable or capped menu, or the decision cap). Census notes {@code imit.*} say which.
     */
    @Override
    public Object hookPrepare(final Game g, final Player player, final String method, final String kind,
            final JsonObject body, final Object objs) {
        if (!wantsHook(g, player) || body == null) {
            return null;
        }
        final int seat = seatOf(g, player);
        final int family = RlSchema.familyOf(kind, method);
        if (!RlSchema.isLearned(family)) {
            note("imit.choice.unlearned." + method);
            return null;
        }
        final String f = imitFam(family);
        note("imit." + f + ".asks");
        if (decIdx >= cfg.maxDecisions) {
            note("imit." + f + ".decCap");
            return null;
        }
        final RlCandidates.Menu m = RlCandidates.build(g, player, method, kind, body, objs,
                family == RlSchema.F_NAME ? seen(g, player, seat) : null);
        if (m == null || m.unposable != null) {
            note("imit." + f + ".unposed");
            return null;
        }
        if (m.trivial) {
            note("imit." + f + ".trivial");
            return null;
        }
        if (m.C() > RlSchema.C_MAX || m.S() > RlSchema.S_MAX) {
            note("imit." + f + ".capped");
            return null;
        }
        final RlFeaturizer.Obs obs = feat.observe(g, player, m.mullK, priv, m);
        m.bind(obs, feat, player);
        return new Shadow(seat, m, obs, frame(seat, g, m, obs));
    }

    /**
     * The prepared frame is sent (the server's row holds the policy's own sample and log-prob, as every overridden
     * row's) and the decision is overridden; the tape row holds the policy's answer until {@link #hookAnswered} names
     * the one played.
     */
    @Override
    public void hookSend(final Game g, final Player player, final Object prepared) {
        if (g == game && voidReason == null && prepared instanceof Shadow) {
            send((Shadow) prepared);
        }
    }

    private boolean send(final Shadow s) {
        if (s.dec >= 0) {
            return true;
        }
        if (s.dead || decIdx >= cfg.maxDecisions) {
            s.dead = true;
            return false;
        }
        s.frame.decIdx = decIdx;
        final RlWire.Decision d = decide(s.frame);
        if (d == null) {
            s.dead = true;
            return false;
        }
        // neither the played answer (not known yet) nor an illegal policy answer is a row: the frame was sent, so the
        // decision is still counted, with no steps
        final boolean ok = d.status == RlWire.ST_OK && s.m.validate(d.steps) == null;
        unkNames += s.obs.unknownNames;
        c(s.m.family).asks++;
        noteSent(s.seat, s.m.family, s.m, s.frame, ok ? d.steps : new short[0]);
        noteVersion(s.seat, controllers[s.seat].substring(3), d.policyVersion);
        searchOverride(s.frame.decIdx);
        s.dec = s.frame.decIdx;
        s.row = dec.get(dec.size() - 1).getAsJsonArray();
        imitAdded.add(s.dec);
        if (s.m.family == RlSchema.F_PRIORITY) {
            imitHookRows++;
        } else {
            imitChoiceRows++;
        }
        note("imit." + imitFam(s.m.family) + ".rows");
        return true;
    }

    /** The answer played on a sent shadow row: the tape row's steps and the label. */
    private void label(final Shadow s, final short[] steps, final int reason) {
        final JsonArray st = new JsonArray();
        for (short x : steps) {
            st.add(x);
        }
        s.row.set(4, st);
        imitMark(s.seat, s.dec, reason, steps);
        note("imit." + imitFam(s.m.family) + ".labelled");
    }

    private void unmatched(final int family, final String why, final JsonObject echo) {
        imitMapFailed++;
        note("imit." + imitFam(family) + ".unmatched." + why);
        if (IMIT_DEBUG) {
            System.err.println("[imit] unmatched " + RlSchema.familyName(family) + " " + why + " " + echo);
        }
    }

    /** Diagnosis only (-Drl.imitDebug=true): each answer of a followed line that no candidate names, to stderr. */
    static final boolean IMIT_DEBUG = Boolean.getBoolean("rl.imitDebug");

    /** How the bridge found a labelled line step on the menu (the echo's {@code match}), as a census note. */
    private void noteMatch(final JsonObject echo) {
        if (echo != null && echo.has("match") && !echo.get("match").isJsonNull()) {
            note("imit.prio.match." + echo.get("match").getAsString());
        }
    }

    /** Why a priority echo names no candidate (generic: the kind of mismatch, never a card). */
    private static String whyPriority(final JsonObject echo, final short[] steps) {
        if (echo != null && echo.has("why")) {
            return echo.get("why").getAsString();
        }
        if (echo == null || !echo.has("choice") || echo.get("choice").isJsonNull()) {
            return "offMenu";
        }
        return steps == null ? "x" : "invalid";
    }

    @Override
    public void hookAnswered(final Game g, final Player player, final Object prepared, final JsonObject hookAnswer) {
        hookAnswered(g, player, prepared, hookAnswer, null);
    }

    /**
     * The answer played to an ask of a followed line, in the ask's answer shape. {@code prepared} =
     * {@link #hookPrepare}'s frame: it is sent now unless {@link #hookSend} already did, the decision is overridden, and
     * when the menu names the answer it is labelled {@link #IMIT_LINE} (a priority) or {@link #IMIT_LINECHOICE} (any
     * other ask); a two-frame ask's second frame is a row of its own. Null = the priority the seat's search just handed
     * over: that decision's label. {@code decision}: a priority's ability as the line prepared it; its targets become
     * TARGETS rows (the seat would have been asked them; the line set them itself).
     */
    @Override
    public void hookAnswered(final Game g, final Player player, final Object prepared, final JsonObject hookAnswer,
            final Object decision) {
        if (g != game || voidReason != null) {
            return;
        }
        if (prepared == null) {
            final Object[] h = imitHandoff;
            imitHandoff = null;
            if (h == null) {
                return;
            }
            final RlCandidates.Menu m = (RlCandidates.Menu) h[1];
            final short[] steps = priorityXSet(m, hookAnswer) ? m.fromEcho(hookAnswer) : null;
            imitFloatHandoff = null;
            if (steps == null || m.validate(steps) != null) {
                final String why = whyPriority(hookAnswer, steps);
                unmatched(RlSchema.F_PRIORITY, why, hookAnswer);
                if ("mana".equals(why)) {
                    // the row exists (the seat's own DECIDE): it may take the action the mana is floated for
                    final Shadow s = new Shadow(seatOf(g, player), m, (RlFeaturizer.Obs) h[3], null);
                    s.dec = (Integer) h[0];
                    s.row = (JsonArray) h[2];
                    imitFloatHandoff = s;
                }
                return;
            }
            final JsonArray st = new JsonArray();
            for (short x : steps) {
                st.add(x);
            }
            ((JsonArray) h[2]).set(4, st); // the tape row carries the answer played
            final int seat = seatOf(g, player);
            imitMark(seat, (Integer) h[0], IMIT_LINE, steps);
            note("imit.prio.labelled");
            noteMatch(hookAnswer);
            lineTargets(seat, g, player, (RlFeaturizer.Obs) h[3], decision);
            return;
        }
        if (!(prepared instanceof Shadow)) {
            return;
        }
        final Shadow s = (Shadow) prepared;
        if (!send(s)) {
            return;
        }
        final RlCandidates.Menu m = s.m;
        if (RlSchema.isTwoFrame(m.family)) {
            final Object[] two = m.fromEchoTwoFrame(hookAnswer);
            if (two == null) {
                unmatched(m.family, "map", hookAnswer);
                return;
            }
            label(s, (short[]) two[0], IMIT_LINECHOICE);
            final RlCandidates.Menu m2 = (RlCandidates.Menu) two[1];
            if (m2 != null && !m2.trivial && m2.unposable == null && m2.C() <= RlSchema.C_MAX) {
                m2.bind(s.obs, feat, player);
                final Shadow s2 = new Shadow(s.seat, m2, s.obs, frame(s.seat, g, m2, s.obs));
                if (send(s2)) {
                    label(s2, (short[]) two[2], IMIT_LINECHOICE);
                }
            }
            return;
        }
        final boolean prio = m.family == RlSchema.F_PRIORITY;
        short[] steps = !prio || priorityXSet(m, hookAnswer) ? m.fromEcho(hookAnswer) : null;
        if (steps != null && m.validate(steps) != null) {
            steps = null;
        }
        if (steps == null && m.family == RlSchema.F_TARGETS && decision instanceof SpellAbility) {
            // a targeted spell or ability on the stack: the echo's id is not the menu's; the objects are
            steps = m.fromTargetsOf((SpellAbility) decision);
            if (steps != null) {
                note("imit.choice.TARGETS.byObject");
            }
        }
        if (steps == null) {
            // "empty": the answerer picked nothing where the ask requires a pick (no candidate set names that)
            final boolean empty = !prio && hookAnswer != null && hookAnswer.has("choices")
                    && hookAnswer.get("choices").isJsonArray() && hookAnswer.getAsJsonArray("choices").size() == 0;
            unmatched(m.family, prio ? whyPriority(hookAnswer, steps) : empty ? "empty" : "map", hookAnswer);
            return;
        }
        label(s, steps, prio ? IMIT_LINE : IMIT_LINECHOICE);
        if (prio) {
            noteMatch(hookAnswer);
            lineTargets(s.seat, g, player, s.obs, decision);
        }
    }

    /**
     * A line priority answered with a mana ability takes the line's next action as its label when its own menu names
     * that action ({@code prepared}: that priority's frame, or null for the handed-over one). The mana was floated to
     * pay it, and the seat's action space has no mana abilities: there the answer at that priority is the action.
     */
    @Override
    public void hookRelabel(final Game g, final Player player, final Object prepared, final JsonObject answer) {
        if (g != game || voidReason != null) {
            return;
        }
        final Shadow s = prepared == null ? imitFloatHandoff : prepared instanceof Shadow ? (Shadow) prepared : null;
        if (prepared == null) {
            imitFloatHandoff = null;
        }
        if (s == null || s.dec < 0 || imit.containsKey(s.dec)) {
            return;
        }
        short[] steps = priorityXSet(s.m, answer) ? s.m.fromEcho(answer) : null;
        if (steps == null || steps.length != 1 || s.m.validate(steps) != null) {
            note("imit.prio.float.offMenu");
            return;
        }
        label(s, steps, IMIT_LINE);
        imitMapFailed--;
        note("imit.prio.float.labelled");
    }

    /** The handed-over priority the hook answered with a mana ability (see {@link #hookRelabel}), or null. */
    private Shadow imitFloatHandoff;

    /**
     * False when the echoed ability has an X the line has not set yet (the payment chooses it) and the menu offers
     * that ability at more than one X: no candidate is the answer played.
     */
    private static boolean priorityXSet(final RlCandidates.Menu m, final JsonObject echo) {
        if (echo == null || !echo.has("xUnset") || !echo.has("choice") || echo.get("choice").isJsonNull()) {
            return true;
        }
        final int k = echo.get("choice").getAsInt();
        int n = 0;
        for (int i = 0; i < m.C(); i++) {
            final com.google.gson.JsonElement f = m.fragment(i);
            if (f.isJsonObject() && f.getAsJsonObject().has("choice") && f.getAsJsonObject().get("choice").getAsInt() == k) {
                n++;
            }
        }
        return n <= 1;
    }

    /**
     * The targets of a line step. The line plays an ability with its targets already set, so the seat is never asked
     * them: one TARGETS row per targeting ability of the step's chain, as the seat's own ask would name them (the
     * record-mode synthesis, on the priority's observation), overridden and labelled {@link #IMIT_LINECHOICE}.
     */
    private void lineTargets(final int seat, final Game g, final Player player, final RlFeaturizer.Obs obs,
            final Object decision) {
        if (obs == null || !(decision instanceof List) || ((List<?>) decision).isEmpty()
                || !(((List<?>) decision).get(0) instanceof SpellAbility)) {
            return;
        }
        final SpellAbility chosen = (SpellAbility) ((List<?>) decision).get(0);
        for (Object[] t : RlCandidates.targetsFromChosen(g, chosen)) {
            final RlCandidates.Menu tm = (RlCandidates.Menu) t[0];
            final short[] ts = (short[]) t[1];
            note("imit.choice.TARGETS.asks");
            if (tm.forgeIllegal != null || tm.unposable != null || ts == null) {
                note("imit.choice.TARGETS.unposed");
                continue;
            }
            if (tm.trivial) {
                note("imit.choice.TARGETS.trivial");
                continue;
            }
            if (tm.C() > RlSchema.C_MAX || tm.S() > RlSchema.S_MAX) {
                note("imit.choice.TARGETS.capped");
                continue;
            }
            tm.bind(obs, feat, player);
            final Shadow s = new Shadow(seat, tm, obs, frame(seat, g, tm, obs));
            if (!send(s)) {
                return;
            }
            label(s, ts, IMIT_LINECHOICE);
        }
    }

    /** S1: the search hook (implemented by {@link RlSearch}). */
    public interface PrioritySearch {
        /**
         * @return the candidate index to play instead of {@code greedy}, -1 to keep it, or {@link #VOID} to end the game
         *         (the search's CPU cap)
         */
        int decide(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, int greedy, List<SpellAbility> menuObjs);

        /** nestfix-1118: {@code n} real-seat asks were refused inside this decision's search (logged; default none). */
        default void guardRefused(Game g, RlWire.Decide frame, long n, String what) {
        }

        int VOID = -2;

        /**
         * Lane search-bones-1015 (S-b): the search handed this priority to the seat's plan hook (a forced-win line it
         * adopted); the seat gives no answer (the bridge asks the hook again), and the decision is marked overridden.
         */
        int HOOK = -3;

        /** sdcc-imit-1111: the spec's {@code imit} (false by default, and then nothing changes): label the answers. */
        default boolean imit() {
            return false;
        }

        /**
         * sdcc-imit-1111: the kind of component that chose the last answer of {@link #decide}, {@link #decideBlocks} or
         * {@link #decideChoice} (an {@code RlSeat.IMIT_*} code; 0 = none: a rule or a fallback, never imitated).
         */
        default int reason() {
            return 0;
        }

        /**
         * solver-distill-cc-1109 (mullKeep.stopUnfired): the game ends here as a draw, not a void: the arm's rule changes
         * nothing in it, and a paired read plays out only the games the rule touches. Never returned unless that key is on.
         */
        int STOP = -4;

        /**
         * S-t (lane cm-choice-search-1009): after {@link #decide}, the forced answers of a macro departure (the window
         * the seat answers its next choice asks from), or null (always null unless the spec's {@code choices} > 0).
         */
        default ChoiceWindow takeWindow() {
            return null;
        }

        /**
         * R3-CM D2 (lane r3-distill-1010): the seat's window answered a scheduled ask with {@code scheduled} (the policy's
         * own answer was {@code mine}); the search's label sink records it. Called only for a live seat's scheduled hit;
         * a no-op unless the sink is on. Never changes the answer.
         */
        default void scheduledAsk(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, String askKey, int ordinal,
                int scheduled, int mine) {
        }

        /**
         * Lane block-search-1019: after the server's DECISION at a declare-blockers ask (family BLOCK) of the seat, the
         * look-ahead over block assignments may replace it: the steps to play instead, or null to keep the policy's own
         * ({@code greedy}). Always null unless the search's spec turns block search on.
         */
        default short[] decideBlocks(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, short[] greedy,
                Object objs) {
            return null;
        }

        /**
         * attack-holdback-1118: after the server's DECISION at a declare-attackers ask (family ATTACK) of the seat, the
         * attack hold-back search may replace it: the steps to play instead (the policy's declaration less attackers), or
         * null to keep the policy's own ({@code greedy}). Always null unless the search's spec turns it on.
         */
        default short[] decideAttacks(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, short[] greedy,
                Object objs) {
            return null;
        }

        /**
         * choice-scorer-1106: the spec's choice scorer answers this family ({@link #decideChoice}). Always false unless
         * the spec's {@code choiceScorer} is set.
         */
        default boolean choiceAsk(int family) {
            return false;
        }

        /** choice-scorer-1106: the steps to play instead of the policy's {@code greedy}, or null to keep them. */
        default short[] decideChoice(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, short[] greedy) {
            return null;
        }

        /** choice-search-1109: as above, with the ask's menu objects (the bridge's; may be null). */
        default short[] decideChoice(Game g, Player p, RlCandidates.Menu m, RlWire.Decide frame, short[] greedy,
                Object objs) {
            return decideChoice(g, p, m, frame, greedy);
        }
    }

    /**
     * R3-CM (lane r3-distill-1010): the seat the search runs for (the GAME message's {@code search_seat}), or -1 = every RL
     * seat (the default; nothing changes).
     */
    public int searchSeat = -1;
    /**
     * choice-search-1105 (null by default, and then nothing changes): a second look-ahead for one seat ({@link #altSeat}),
     * a paired arm with its own spec in the same game; {@link #search} then runs for the other seat.
     */
    public PrioritySearch searchAlt;
    public int altSeat = -1;

    /** The look-ahead that runs for {@code seat}: the alt seat's own, else the seat's (null = none). */
    private PrioritySearch searchFor(final int seat) {
        if (searchAlt != null && altSeat >= 0) {
            return seat == altSeat ? searchAlt : search;
        }
        return search != null && (searchSeat < 0 || seat == searchSeat) ? search : null;
    }

    /**
     * S-t (lane cm-choice-search-1009; null by default, and then nothing changes): the seat's current choice window, a
     * macro candidate's forced answers to the choice asks of one priority action (live after a macro departure, or in a
     * play-out), or the probe's recorder (a play-out). See {@link ChoiceWindow}.
     */
    public ChoiceWindow window;
    /** S-t: choice answers the window's schedule changed (the tape rows carry the answers played). */
    public int windowOverrides = 0;

    /**
     * S1 policy play-outs (null by default): the first PRIORITY ask of this seat is answered with this choice and never
     * sent (the searched candidate a look-ahead play-out starts with); then this seat is the policy as usual.
     */
    public PlayoutFirst playoutFirst;

    /**
     * Lane search-bones-1015 (S-b, null by default): a turn-plan the seat follows inside a play-out. At each PRIORITY ask
     * of this seat the cursor may name the candidate to answer with (never sent); -1 = the policy decides.
     */
    public PlanCursor planCursor;

    /** S-b: the plan a play-out seat follows (see {@link #planCursor}). */
    public interface PlanCursor {
        int choose(Game g, Player p, RlCandidates.Menu m, List<SpellAbility> menuObjs);
    }

    /** S-b proposals (null by default): the asks of this seat whose answer is sampled ({@link Endpoint#decideSampled}). */
    public java.util.function.BiPredicate<Game, RlWire.Decide> sampleIf;

    /** S-b proposals (null by default): told every PRIORITY answer of this seat (the menu choice: 0 = pass). */
    public PriorityTrace priorityTrace;

    public interface PriorityTrace {
        void answered(Game g, Player p, RlCandidates.Menu m, List<SpellAbility> menuObjs, int choice);

        /** unified-search-1106: the same, with the answer's announced X (-1 = none). */
        default void answered(Game g, Player p, RlCandidates.Menu m, List<SpellAbility> menuObjs, int choice, int x) {
            answered(g, p, m, menuObjs, choice);
        }
    }

    /** S1: the forced first priority answer of a play-out seat. */
    public interface PlayoutFirst {
        /** The candidate index to answer with, or -1 (the play-out fails; {@link #why} says why). */
        int choose(Game g, Player p, RlCandidates.Menu m, List<SpellAbility> menuObjs,
                java.util.function.Supplier<RlWire.Decide> frame);

        String why();
    }

    /** Diagnosis switch (-Drlseat.recordBare=true): recorder seats delegate before building any candidate or
     *  observation, isolating the bridge's BRIDGE-mode work in a do-no-harm bisect. Off by default. */
    static final boolean RECORD_BARE = Boolean.getBoolean("rlseat.recordBare");

    public interface FrameListener {
        void onFrame(Game game, Player seat, RlWire.Decide frame, RlCandidates.Menu menu, RlFeaturizer.Obs obs,
                short[] steps, JsonObject answer);
    }

    private static final class Census {
        int asks, trivial, sent;
        final Map<String, Integer> menuHist = new TreeMap<>();
        final Map<String, Integer> slotHist = new TreeMap<>();
        int refused, autoRefused;
    }

    private static final class Pending {
        final String method;
        final int seat;
        final Player player;
        final RlCandidates.Menu menu;
        final RlFeaturizer.Obs obs;

        Pending(final String method, final int seat, final Player player, final RlCandidates.Menu menu,
                final RlFeaturizer.Obs obs) {
            this.method = method;
            this.seat = seat;
            this.player = player;
            this.menu = menu;
            this.obs = obs;
        }
    }

    public RlSeat(final RlFeaturizer feat, final Endpoint ep, final Config cfg, final long uid,
            final String[] controllers, final boolean priv) {
        this.feat = feat;
        this.ep = ep;
        this.cfg = cfg;
        this.uid = uid;
        this.controllers = controllers.clone();
        this.priv = priv;
        this.loopGuard = cfg != null && cfg.loopGuard > 0 ? new RlLoopGuard(cfg.loopGuard) : null;
        this.roles = new Role[controllers.length];
        for (int s = 0; s < controllers.length; s++) {
            roles[s] = roleOf(controllers[s]);
            if (roles[s] != Role.RL) {
                lastSlot[s] = controllers[s];
                lastVersion[s] = 0;
                final JsonArray v = new JsonArray();
                v.add(0);
                v.add(s);
                v.add(controllers[s]);
                v.add(0);
                versions.add(v);
            }
        }
    }

    public static Role roleOf(final String controller) {
        if (controller == null) {
            throw new IllegalArgumentException("null controller");
        }
        if (controller.startsWith("rl:") && controller.length() > 3) {
            return Role.RL;
        }
        if ("record".equals(controller)) {
            return Role.RECORD;
        }
        if ("forge".equals(controller)) {
            return Role.FORGE;
        }
        // lane gen-check-1007: unbridged opponent seats the runner builds itself (RlActorBench): Forge AI under one
        // shipped profile ("forge:<Profile>"; the runner refuses an unshipped name) and the K8 look-ahead seat
        if (controller.startsWith("forge:") && controller.length() > 6) {
            return Role.FORGE;
        }
        if ("lookahead:K8".equals(controller)) {
            return Role.FORGE;
        }
        throw new IllegalArgumentException("unknown controller " + controller);
    }

    /** Record-only games (every bridged seat a recorder) are pure observers (see the bridge's observing()). */
    @Override
    public boolean observeOnly() {
        if (NO_ISOLATE) {
            return false;
        }
        for (Role r : roles) {
            if (r == Role.RL) {
                return false;
            }
        }
        return true;
    }

    /** Diagnosis switch (-Drlseat.noIsolate=true): record mode without the observer isolation. Off by default. */
    static final boolean NO_ISOLATE = Boolean.getBoolean("rlseat.noIsolate");

    public void setGame(final Game g) {
        this.game = g;
    }

    public int decisions(final int seat) {
        return sent[seat];
    }

    public int totalSent() {
        return decIdx;
    }

    private int seatOf(final Game g, final Player p) {
        final int i = g.getRegisteredPlayers().indexOf(p);
        return i;
    }

    private Census c(final int family) {
        return census.computeIfAbsent(family, k -> new Census());
    }

    /**
     * Live play (lane live-sc-1009; null by default, and then nothing changes): where the seat would end its game (a void
     * in a bench run: a service or protocol fault, max_decisions), it calls this with the reason instead and answers
     * nothing, so Forge decides that ask. The live runner then stops asking the seat: a player's game is never ended by
     * the seat's faults.
     */
    public java.util.function.Consumer<String> onFault;

    private void endGame(final String reason) {
        if (onFault != null) {
            onFault.accept(reason);
            return;
        }
        if (voidReason == null) {
            voidReason = reason;
        }
        if (game != null && !game.isGameOver()) {
            game.setGameOver(GameEndReason.Draw);
        }
    }

    private void ok(final String method) {
        okAnswers.merge(method, 1, Integer::sum);
    }

    // ------------------------------------------------------------------------------------------------ asks

    @Override
    public JsonObject answer(final Game g, final Player player, final String kind, final JsonObject body) {
        return answer(g, player, null, kind, body, null);
    }

    @Override
    public JsonObject answer(final Game g, final Player player, final String method, final String kind,
            final JsonObject body, final Object objs) {
        final JsonObject a = loopGuard == null ? answer0(g, player, method, kind, body, objs)
                : guarded(g, player, method, kind, body, objs);
        final Map<String, Integer> fl = forgeLog;
        if (fl != null) {
            // review #123 S3-1 (true-world re-plays only): every ask by method, and those Forge AI answered by family
            synchronized (fl) {
                if (method != null && askLog != null) {
                    askLog.merge(method, 1, Integer::sum);
                }
                if (a == null || isDelegate(a)) {
                    fl.merge(RlSchema.familyName(RlSchema.familyOf(kind, method)), 1, Integer::sum);
                }
            }
        }
        return a;
    }

    /**
     * Review #123 S3-1 (null = off, the default, and then nothing is recorded): the census of a true-world play-out
     * seat: the asks Forge AI answered (no answer, or a delegate), by family; every ask by method ({@link #askLog}).
     * Shared by the re-play's seats; guarded by {@code forgeLog}'s monitor. Never changes an answer.
     */
    public volatile Map<String, Integer> forgeLog = null;
    public volatile Map<String, Integer> askLog = null;

    /** Times the loop guard answered a "Cancel Search?" confirm yes (0 without the guard). */
    public int loopGuardHits() {
        return loopGuard == null ? 0 : loopGuard.hits;
    }

    /**
     * Live play (lane forge-live-fixes-1012): {@link #answer0} under the loop guard ({@link RlLoopGuard}). The guard sees
     * every ask of this game; it answers only the "Cancel Search?" confirm that follows the K+1-th identical card ask the
     * RL seat answered with no card, after K no-answers to that confirm in a row: yes, here, never sent. Every other ask
     * is answered by {@link #answer0} exactly as without the guard.
     */
    private JsonObject guarded(final Game g, final Player player, final String method, final String kind,
            final JsonObject body, final Object objs) {
        if (g != game) {
            return answer0(g, player, method, kind, body, objs);
        }
        final int seat = seatOf(g, player);
        final boolean rl = !g.isGameOver() && voidReason == null && seat >= 0 && seat < roles.length
                && roles[seat] == Role.RL;
        if (rl && loopGuard.fires(method, kind, body)) {
            lastAnswered.remove(method);
            lastAnswered2.remove(method);
            c(RlSchema.F_CONFIRM).asks++;
            lastAnswered.put(method, -1);
            lastFamily.put(method, RlSchema.F_CONFIRM);
            ok(method);
            final JsonObject o = new JsonObject();
            o.addProperty("seat", seat);
            o.addProperty("turn", g.getPhaseHandler().getTurn());
            o.addProperty("source", loopGuard.lastHost);
            o.addProperty("prompt", body.has("message") ? body.get("message").getAsString() : "");
            o.addProperty("cards", loopGuard.lastCards);
            o.addProperty("cycles", loopGuard.lastCycles);
            o.addProperty("answer", "yes");
            o.addProperty("decisions", decIdx);
            o.addProperty("hits", loopGuard.hits);
            if (cfg.loopGuardLog) {
                System.err.println("[loop-guard] " + o);
            }
            final JsonObject yes = new JsonObject();
            yes.addProperty("yes", true);
            return yes;
        }
        final JsonObject ans = answer0(g, player, method, kind, body, objs);
        loopGuard.saw(rl, method, kind, body, objs, ans);
        return ans;
    }

    private JsonObject answer0(final Game g, final Player player, final String method, final String kind,
            final JsonObject body, final Object objs) {
        if (g != game || g.isGameOver() || voidReason != null) {
            return null;
        }
        final int seat = seatOf(g, player);
        if (seat < 0 || seat >= roles.length || roles[seat] == Role.FORGE) {
            return null;
        }
        final int family = RlSchema.familyOf(kind, method);
        imitHandoff = null;
        if (window != null && roles[seat] == Role.RL && window.endsAt(g, family)) {
            // S-t: the seat's next priority with an empty stack (or a new turn) ends the action's choice window
            window.saw(RlSchema.F_PRIORITY, family == RlSchema.F_PRIORITY && g.getStack().isEmpty() ? "closedAtPriority"
                    : "closedAtNewTurn");
            window.close();
            window = null;
        } else if (window != null && window.isOpen() && roles[seat] == Role.RL && family == RlSchema.F_PRIORITY) {
            window.saw(RlSchema.F_PRIORITY, "withStack");
        }
        if (family == RlSchema.F_PRIORITY) {
            lastAnswered.clear();
            lastAnswered2.clear();
        } else if (method != null) {
            lastAnswered.remove(method);
            lastAnswered2.remove(method);
        }
        if (family > 0) {
            c(family).asks++;
        }
        if (!RlSchema.isLearned(family)) {
            return null; // the mechanical kinds: Forge decides (forge_decided by method)
        }
        if (RECORD_BARE && roles[seat] == Role.RECORD) {
            return null; // diagnosis only: the bridge's own BRIDGE-mode work, none of the seat's
        }
        final RlCandidates.Menu m = RlCandidates.build(g, player, method, kind, body, objs,
                family == RlSchema.F_NAME ? seen(g, player, seat) : null);
        if (family == RlSchema.F_TARGETS && m != null) {
            note("targets." + m.origin + ".asks");
        }
        // S-t: a choice ask inside the seat's open window (null otherwise: nothing below reads these)
        final String wAsk = window != null && window.isOpen() && roles[seat] == Role.RL && family != RlSchema.F_PRIORITY
                && m != null ? ChoiceWindow.askKey(family, method, m, body) : null;
        final int wOrd = wAsk == null ? -1 : window.nextOrdinal(wAsk);
        if (m == null || m.unposable != null) {
            if (wAsk != null) {
                window.saw(family, "unposed");
                window.notPosed(wAsk, wOrd, false);
            }
            forgeDecidedExtra.merge("unposed:" + RlSchema.familyName(family), 1, Integer::sum);
            return null;
        }
        if (playoutFirst != null && family == RlSchema.F_PRIORITY && roles[seat] == Role.RL) {
            return forcedFirst(g, player, seat, method, m, objs);
        }
        if (planCursor != null && family == RlSchema.F_PRIORITY && roles[seat] == Role.RL && objs instanceof List) {
            // search-bones-1015 (S-b play-outs): the plan's step, never sent
            @SuppressWarnings("unchecked")
            final List<SpellAbility> menuObjs = (List<SpellAbility>) objs;
            final int idx = planCursor.choose(g, player, m, menuObjs);
            if (idx >= 0 && idx < m.C() && m.validate(new short[] {(short) idx}) == null) {
                final JsonObject ans = m.answer(new short[] {(short) idx});
                lastAnswered.put(method, -1);
                lastFamily.put(method, RlSchema.F_PRIORITY);
                ok(method);
                if (priorityTrace != null) {
                    priorityTrace.answered(g, player, m, menuObjs, ans.get("choice").getAsInt(), ans.has("x") ? ans.get("x").getAsInt() : -1);
                }
                return ans;
            }
        }
        if (m.trivial) {
            if (wAsk != null) {
                window.saw(family, "trivial");
                window.notPosed(wAsk, wOrd, true);
            }
            c(family).trivial++;
            if (family == RlSchema.F_TARGETS) {
                note("targets." + m.origin + ".trivial");
            }
            if (roles[seat] == Role.RECORD) {
                return null;
            }
            final JsonObject ta = RlSchema.isTwoFrame(family) ? m.answerTwoFrame(m.trivialSteps, null, null)
                    : m.answer(m.trivialSteps);
            if (isDelegate(ta)) {
                forgeDecidedExtra.merge("forgeChoice:" + RlSchema.familyName(family), 1, Integer::sum);
                return ta;
            }
            lastAnswered.put(method, -1);
            lastFamily.put(method, family);
            ok(method);
            return ta;
        }
        if (m.C() > RlSchema.C_MAX || m.S() > RlSchema.S_MAX) {
            if (wAsk != null) {
                window.saw(family, "capped");
                window.notPosed(wAsk, wOrd, false);
            }
            forgeDecidedExtra.merge((m.C() > RlSchema.C_MAX ? "capC:" : "capS:") + RlSchema.familyName(family), 1,
                    Integer::sum);
            return null;
        }
        if (roles[seat] == Role.RL && family == RlSchema.F_PRIORITY && cfg.capActions > 0) {
            final int turn = g.getPhaseHandler().getTurn();
            final int[] ta = turnActs[seat];
            if (ta[0] != turn) {
                ta[0] = turn;
                ta[1] = 0;
            }
            if (ta[1] >= cfg.capActions) {
                capHits++;
                lastAnswered.put(method, -1);
                lastFamily.put(method, family);
                ok(method);
                final JsonObject pass = new JsonObject();
                pass.addProperty("choice", 0);
                return pass;
            }
        }
        if (decIdx >= cfg.maxDecisions) {
            endGame("max_decisions");
            return null;
        }
        if (roles[seat] == Role.RECORD) {
            final java.util.Random live = observeOnly() ? forge.util.MyRandom.getThreadRandom() : null;
            final int[] snap = observeOnly() ? idValues() : null;
            if (snap != null) {
                forge.util.MyRandom.setThreadRandom(new java.util.Random(0x0B5E47EL));
            }
            try {
                final RlFeaturizer.Obs ro = feat.observe(g, player, m.mullK, priv, m);
                unkNames += ro.unknownNames;
                m.bind(ro, feat, player);
                pending.push(new Pending(method, seat, player, m, ro));
            } finally {
                if (snap != null) {
                    forge.util.MyRandom.setThreadRandom(live);
                    restoreIds(snap);
                }
            }
            while (pending.size() > 32) {
                pending.removeLast();
            }
            return null;
        }
        final RlFeaturizer.Obs obs = feat.observe(g, player, m.mullK, priv, m);
        unkNames += obs.unknownNames;
        m.bind(obs, feat, player);
        // ---- RL seat: DECIDE → DECISION
        final RlWire.Decide frame = frame(seat, g, m, obs);
        final RlWire.Decision d = decide(frame);
        if (d == null) {
            return null;
        }
        final String bad = d.status == RlWire.ST_OK ? m.validate(d.steps) : null;
        if (bad != null) {
            System.err.println("[rlseat] invalid DECISION steps for dec " + frame.decIdx + ": " + bad);
            endGame("server_error");
            return null;
        }
        final PrioritySearch search = searchFor(seat); // choice-search-1105: the seat's own look-ahead (alt arm or the game's)
        if (search != null && family == RlSchema.F_PRIORITY
                && d.status == RlWire.ST_OK && objs instanceof List) {
            // S1: the look-ahead over the policy's own priority decision (the policy's choice is its default)
            @SuppressWarnings("unchecked")
            final List<SpellAbility> menuObjs = (List<SpellAbility>) objs;
            int alt;
            forge.ai.simulation.SearchGuard.enter(g); // nestfix-1118: the look-ahead never asks a real seat
            try {
                alt = search.decide(g, player, m, frame, d.steps[0], menuObjs);
            } catch (forge.ai.simulation.SearchGuard.RealSeatAsk e) {
                alt = -1; // the policy's own answer stands
            } finally {
                forge.ai.simulation.SearchGuard.exit(g);
            }
            guardRefusals(g, frame, search);
            if (alt == PrioritySearch.VOID) {
                endGame("cpu_cap");
                return null;
            }
            if (alt == PrioritySearch.STOP) {
                if (!g.isGameOver()) {
                    g.setGameOver(GameEndReason.Draw);
                }
                return null;
            }
            if (alt == PrioritySearch.HOOK) {
                // search-bones-1015: the seat's plan hook plays this priority (the bridge asks it again)
                noteSent(seat, family, m, frame, d.steps);
                noteVersion(seat, controllers[seat].substring(3), d.policyVersion);
                overridden.add(frame.decIdx);
                forgeDecidedExtra.merge("planHook", 1, Integer::sum);
                if (imitOn(seat)) {
                    imitHandoff = new Object[] {frame.decIdx, m, dec.get(dec.size() - 1), obs}; // sdcc-imit-1111
                }
                return null;
            }
            if (alt >= 0 && alt != d.steps[0]) {
                if (m.validate(new short[] {(short) alt}) != null) {
                    System.err.println("[rlseat] search answered an invalid candidate " + alt + " for dec " + frame.decIdx);
                    endGame("server_error");
                    return null;
                }
                d.steps = new short[] {(short) alt};
                searchDepartures++;
                searchOverride(frame.decIdx);
                imitMark(seat, frame.decIdx, search.reason(), d.steps);
            }
            final ChoiceWindow w = search.takeWindow();
            if (w != null) {
                // S-t: a macro departure: the action's choice asks are answered from its schedule until the window ends
                if (window != null) {
                    window.close();
                }
                window = w;
                window.open(g.getPhaseHandler().getTurn());
            }
        }
        if (search != null && family == RlSchema.F_BLOCK
                && d.status == RlWire.ST_OK) {
            // block-search-1019: the look-ahead over block assignments (the policy's own declaration is its default; a
            // no-op unless the spec turns block search on)
            short[] alt;
            forge.ai.simulation.SearchGuard.enter(g); // nestfix-1118
            try {
                alt = search.decideBlocks(g, player, m, frame, d.steps, objs);
            } catch (forge.ai.simulation.SearchGuard.RealSeatAsk e) {
                alt = null;
            } finally {
                forge.ai.simulation.SearchGuard.exit(g);
            }
            guardRefusals(g, frame, search);
            if (alt != null && !java.util.Arrays.equals(alt, d.steps)) {
                final String badAlt = m.validate(alt);
                if (badAlt != null) {
                    System.err.println("[rlseat] block search answered invalid steps for dec " + frame.decIdx + ": " + badAlt
                            + "; the policy's own declaration stands");
                } else {
                    d.steps = alt;
                    searchDepartures++;
                    searchOverride(frame.decIdx);
                    imitMark(seat, frame.decIdx, search.reason(), d.steps);
                }
            }
        }
        if (search != null && family == RlSchema.F_ATTACK
                && d.status == RlWire.ST_OK) {
            // attack-holdback-1118: the attack hold-back search (the policy's own declaration is its default; a no-op
            // unless the spec turns it on)
            short[] alt;
            forge.ai.simulation.SearchGuard.enter(g);
            try {
                alt = search.decideAttacks(g, player, m, frame, d.steps, objs);
            } catch (forge.ai.simulation.SearchGuard.RealSeatAsk e) {
                alt = null;
            } finally {
                forge.ai.simulation.SearchGuard.exit(g);
            }
            guardRefusals(g, frame, search);
            if (alt != null && !java.util.Arrays.equals(alt, d.steps)) {
                final String badAlt = m.validate(alt);
                if (badAlt != null) {
                    System.err.println("[rlseat] attack search answered invalid steps for dec " + frame.decIdx + ": " + badAlt
                            + "; the policy's own declaration stands");
                } else {
                    d.steps = alt;
                    searchDepartures++;
                    searchOverride(frame.decIdx);
                    imitMark(seat, frame.decIdx, search.reason(), d.steps);
                }
            }
        }
        if (search != null && d.status == RlWire.ST_OK && search.choiceAsk(family)) {
            // choice-scorer-1106: the options applied on copies, one batched value pass (the policy's answer is the default)
            short[] alt;
            forge.ai.simulation.SearchGuard.enter(g); // nestfix-1118
            try {
                alt = search.decideChoice(g, player, m, frame, d.steps, objs); // choice-search-1109: + objs
            } catch (forge.ai.simulation.SearchGuard.RealSeatAsk e) {
                alt = null;
            } finally {
                forge.ai.simulation.SearchGuard.exit(g);
            }
            guardRefusals(g, frame, search);
            if (alt != null && m.validate(alt) == null) {
                if (!java.util.Arrays.equals(alt, d.steps)) {
                    searchOverride(frame.decIdx); // an answer equal to the policy's own stays the policy's choice
                    imit.remove(frame.decIdx);
                    imitMark(seat, frame.decIdx, search.reason(), alt);
                    searchDepartures++;
                }
                d.steps = alt;
            }
        }
        if (wAsk != null && !(d.status == RlWire.ST_OK && d.steps.length <= 1)) {
            window.saw(family, d.status == RlWire.ST_OK ? "multiStep" : "delegated");
        }
        if (wAsk != null && d.status == RlWire.ST_OK && d.steps.length <= 1) {
            // S-t: the probe records the ask (the policy's prior and answer); a schedule answers it
            final int mine = d.steps.length == 1 ? d.steps[0] : -1;
            if (window.wants(family, m)) {
                window.saw(family, "recorded");
                // the prior is the policy's first-step distribution over the candidates: SCORE takes SINGLE frames,
                // and a one-pick SUBSET frame's candidate logits are the same (the candidate encoder does not read the
                // mode); an optional pick's STOP mass is left out (the prior is conditional on picking a candidate)
                final int mo = frame.mode, mi = frame.minPick, ma = frame.maxPick;
                final byte[] sp;
                try {
                    frame.mode = RlSchema.M_SINGLE;
                    frame.minPick = 1;
                    frame.maxPick = 1;
                    sp = RlWire.encodeDecide(frame);
                } finally {
                    frame.mode = mo;
                    frame.minPick = mi;
                    frame.maxPick = ma;
                }
                window.record(wAsk, wOrd, family, m, player, sp, mine);
            } else {
                window.saw(family, ChoiceWindow.singlePick(m) ? "otherFamily" : "notOnePick");
            }
            final int forced = window.scheduledAnswer(wAsk, wOrd, m, player, mine);
            if (forced >= 0 && forced != mine && m.validate(new short[] {(short) forced}) == null) {
                d.steps = new short[] {(short) forced};
                windowOverrides++;
                searchOverride(frame.decIdx);
                imit.remove(frame.decIdx);
                imitMark(seat, frame.decIdx, IMIT_WINDOW, d.steps);
            }
            if (forced >= 0 && search != null && m.validate(new short[] {(short) forced}) == null) {
                // r3-distill-1010: the label sink's choice record (a no-op unless the sink is on)
                search.scheduledAsk(g, player, m, frame, wAsk, wOrd, forced, mine);
            }
        }
        noteSent(seat, family, m, frame, d.steps);
        noteVersion(seat, controllers[seat].substring(3), d.policyVersion);
        if (family == RlSchema.F_TARGETS) {
            note("targets." + m.origin + ".sent");
        }
        if (d.status == RlWire.ST_DELEGATE) {
            imit.remove(frame.decIdx);
            overridden.add(frame.decIdx);
            forgeDecidedExtra.merge("serverDelegate:" + RlSchema.familyName(family), 1, Integer::sum);
            return null;
        }
        // two-frame families (SCRY, SURVEIL): the PERMUTE frame over the cards kept on top, if two or more
        RlCandidates.Menu m2 = null;
        RlWire.Decide frame2 = null;
        short[] steps2 = null;
        if (RlSchema.isTwoFrame(family)) {
            m2 = m.secondFrame(d.steps);
            if (m2 != null && m2.unposable == null && !m2.trivial) {
                if (decIdx >= cfg.maxDecisions) {
                    endGame("max_decisions");
                    return null;
                }
                if (m2.C() > RlSchema.C_MAX) {
                    imit.remove(frame.decIdx);
                    overridden.add(frame.decIdx);
                    forgeDecidedExtra.merge("cMaxSecondFrame:" + RlSchema.familyName(family), 1, Integer::sum);
                    return null;
                }
                m2.bind(obs, feat, player);
                frame2 = frame(seat, g, m2, obs);
                final RlWire.Decision d2 = decide(frame2);
                if (d2 == null) {
                    return null;
                }
                if (d2.status == RlWire.ST_DELEGATE) {
                    imit.remove(frame.decIdx);
                    overridden.add(frame.decIdx);
                    overridden.add(frame2.decIdx);
                    forgeDecidedExtra.merge("serverDelegate:" + RlSchema.familyName(family), 1, Integer::sum);
                    return null;
                }
                final String bad2 = d2.status == RlWire.ST_OK ? m2.validate(d2.steps) : null;
                if (d2.status != RlWire.ST_OK || bad2 != null) {
                    System.err.println("[rlseat] invalid second-frame DECISION for dec " + frame2.decIdx + ": "
                            + (bad2 != null ? bad2 : "status " + d2.status));
                    endGame("server_error");
                    return null;
                }
                noteSent(seat, family, m2, frame2, d2.steps);
                noteVersion(seat, controllers[seat].substring(3), d2.policyVersion);
                steps2 = d2.steps;
            } else if (m2 != null && m2.trivial) {
                c(family).trivial++;
                steps2 = m2.trivialSteps;
            }
        }
        final JsonObject ans = RlSchema.isTwoFrame(family) ? m.answerTwoFrame(d.steps, m2, steps2) : m.answer(d.steps);
        if (listener != null) {
            listener.onFrame(g, player, frame, m, obs, d.steps, ans);
            if (frame2 != null) {
                listener.onFrame(g, player, frame2, m2, obs, steps2, ans);
            }
        }
        if (isDelegate(ans)) {
            // NAME's "Forge's choice": the seat's decision is to let Forge name (delegated and counted)
            forgeDecidedExtra.merge("forgeChoice:" + RlSchema.familyName(family), 1, Integer::sum);
            return ans;
        }
        lastAnswered.put(method, frame.decIdx);
        if (frame2 != null) {
            lastAnswered2.put(method, frame2.decIdx);
        }
        lastFamily.put(method, family);
        ok(method);
        if (family == RlSchema.F_PRIORITY && priorityTrace != null && objs instanceof List && roles[seat] == Role.RL) {
            // search-bones-1015 (S-b proposals): the recorder sees the answer played
            @SuppressWarnings("unchecked")
            final List<SpellAbility> menuObjs = (List<SpellAbility>) objs;
            priorityTrace.answered(g, player, m, menuObjs, ans.get("choice").getAsInt(), ans.has("x") ? ans.get("x").getAsInt() : -1);
        }
        if (family == RlSchema.F_PRIORITY && ans.get("choice").getAsInt() > 0) {
            final int turn = g.getPhaseHandler().getTurn();
            final int[] ta = turnActs[seat];
            if (ta[0] != turn) {
                ta[0] = turn;
                ta[1] = 0;
            }
            ta[1]++;
        }
        return ans;
    }

    /**
     * S1 policy play-outs: the first PRIORITY ask of the play-out seat, answered with the searched candidate (never sent).
     * No match ends the play-out game as {@code server_error} with {@link #fatal} set (the look-ahead counts the
     * play-out as failed).
     */
    private JsonObject forcedFirst(final Game g, final Player player, final int seat, final String method,
            final RlCandidates.Menu m, final Object objs) {
        final PlayoutFirst pf = playoutFirst;
        playoutFirst = null;
        @SuppressWarnings("unchecked")
        final List<SpellAbility> menuObjs = objs instanceof List ? (List<SpellAbility>) objs : java.util.Collections.emptyList();
        final int idx;
        try {
            idx = pf.choose(g, player, m, menuObjs, () -> {
                final RlFeaturizer.Obs o = feat.observe(g, player, m.mullK, priv, m);
                m.bind(o, feat, player);
                return frame(seat, g, m, o);
            });
        } catch (RuntimeException e) {
            fatal = "play-out first action: " + e;
            endGame("server_error");
            return null;
        }
        if (idx < 0 || idx >= m.C()) {
            fatal = "play-out first action: " + pf.why();
            endGame("server_error");
            return null;
        }
        final JsonObject ans = m.answer(new short[] {(short) idx});
        if (window != null) {
            // S-t: the searched action's choice window (a macro's schedule, or the probe's recorder) opens here
            window.open(g.getPhaseHandler().getTurn());
            window.saw(RlSchema.F_PRIORITY, ans.get("choice").getAsInt() > 0 ? "openedOnAction" : "openedOnPass");
        }
        lastAnswered.put(method, -1);
        lastFamily.put(method, RlSchema.F_PRIORITY);
        ok(method);
        if (ans.get("choice").getAsInt() > 0) {
            final int turn = g.getPhaseHandler().getTurn();
            final int[] ta = turnActs[seat];
            if (ta[0] != turn) {
                ta[0] = turn;
                ta[1] = 0;
            }
            ta[1]++;
        }
        return ans;
    }

    /** nestfix-1118: search asks refused on the real game (SearchGuard), counted on the game and logged as a row. */
    public long searchGuardRefusals;

    private void guardRefusals(final Game g, final RlWire.Decide frame, final PrioritySearch search) {
        final long seen = forge.ai.simulation.SearchGuard.takeSeen(g);
        if (seen > 0) {
            forgeDecidedExtra.merge("searchGuardSeen", (int) seen, Integer::sum); // counted only, nothing refused
        }
        final long n = forge.ai.simulation.SearchGuard.takeBlocked(g);
        if (n <= 0) {
            return;
        }
        final String what = forge.ai.simulation.SearchGuard.takeLast(g);
        searchGuardRefusals += n;
        forgeDecidedExtra.merge("searchGuard", (int) n, Integer::sum);
        System.err.println("[search-guard] dec " + frame.decIdx + ": " + n + " real-seat ask(s) refused inside the search, last "
                + what);
        if (search != null) {
            search.guardRefused(g, frame, n, what);
        }
    }

    /** DECIDE → DECISION for one frame; null (the game is ended as server_error) on any transport or protocol fault. */
    private RlWire.Decision decide(final RlWire.Decide frame) {
        final RlWire.Decision d;
        try {
            final java.util.function.BiPredicate<Game, RlWire.Decide> si = sampleIf;
            d = si != null && si.test(game, frame) ? ep.decideSampled(RlWire.encodeDecide(frame), frame)
                    : ep.decide(RlWire.encodeDecide(frame));
        } catch (RlClient.ServerError e) {
            fatal = "server: " + e.getMessage();
            endGame("server_error");
            return null;
        } catch (IOException | RuntimeException e) {
            fatal = "transport: " + e;
            endGame("server_error");
            return null;
        }
        if (d.gameUid != uid || d.decIdx != frame.decIdx) {
            fatal = "DECISION for " + Long.toUnsignedString(d.gameUid) + "/" + d.decIdx + ", expected "
                    + Long.toUnsignedString(uid) + "/" + frame.decIdx;
            endGame("server_error");
            return null;
        }
        if (d.status == RlWire.ST_ERROR) {
            endGame("server_error");
            return null;
        }
        return d;
    }

    private static boolean isDelegate(final JsonObject a) {
        return a != null && a.has("delegate") && a.get("delegate").getAsBoolean();
    }

    /** NAME candidates' seen set (see {@link #seenNames}). */
    private List<String> seen(final Game g, final Player player, final int seat) {
        if (seenNames != null) {
            try {
                return seenNames.apply(seat);
            } catch (RuntimeException e) {
                // fall back below
            }
        }
        final List<String> out = new ArrayList<>();
        final Player opp = RlFeaturizer.opponentOf(g, player);
        if (opp == null) {
            return out;
        }
        final forge.game.player.PlayerView viewer = player.getView();
        for (forge.game.zone.ZoneType z : new forge.game.zone.ZoneType[] {forge.game.zone.ZoneType.Battlefield,
                forge.game.zone.ZoneType.Graveyard, forge.game.zone.ZoneType.Exile, forge.game.zone.ZoneType.Hand,
                forge.game.zone.ZoneType.Command}) {
            for (forge.game.card.Card c : opp.getCardsIn(z)) {
                if (!c.isFaceDown() && c.getView().canBeShownTo(viewer) && !out.contains(c.getName())) {
                    out.add(c.getName());
                }
            }
        }
        for (forge.game.spellability.SpellAbilityStackInstance si : g.getStack()) {
            final forge.game.card.Card c = si.getSourceCard();
            if (c != null && si.getActivatingPlayer() == opp && !c.isFaceDown()
                    && c.getView().canBeShownTo(viewer) && !out.contains(c.getName())) {
                out.add(c.getName());
            }
        }
        return out;
    }

    private void note(final String key) {
        notes.merge(key, 1, Integer::sum);
    }

    /** The bridge's census notes (see BenchSession.LocalAnswerer#note). */
    @Override
    public void note(final Game g, final Player player, final String key) {
        if (g == game) {
            note(key);
        }
    }

    /**
     * sdcc-item2-hooks-1115 (offline replay hooks only; nothing else calls it): the DECIDE frame {@link #frame} builds for
     * {@code m} and {@code o}, numbered {@code decIdx}; the seat's own counters are not touched.
     */
    public RlWire.Decide frameAt(final int seat, final Game g, final RlCandidates.Menu m, final RlFeaturizer.Obs o,
            final int decIdx) {
        final RlWire.Decide f = frame(seat, g, m, o);
        f.decIdx = decIdx;
        return f;
    }

    private RlWire.Decide frame(final int seat, final Game g, final RlCandidates.Menu m, final RlFeaturizer.Obs o) {
        final RlWire.Decide f = o.version == 2 ? RlWire.Decide.v2() : new RlWire.Decide();
        f.gameUid = uid;
        f.decIdx = decIdx;
        f.seat = seat;
        f.family = m.family;
        f.mode = m.mode;
        f.flags = (o.hasPriv ? RlWire.F_HAS_PRIV : 0) | (o.truncated ? RlWire.F_TRUNC_TOKENS : 0)
                | (o.droppedRefs ? RlWire.F_DROPPED_REFS : 0);
        f.minPick = m.minPick;
        f.maxPick = m.maxPick;
        f.turn = Math.min(0xffff, g.getPhaseHandler().getTurn());
        f.L = o.L;
        f.D = o.D;
        f.C = m.C();
        f.S = m.S();
        f.P = o.hasPriv ? o.P : 0;
        f.tokCard = o.tokCard;
        f.tokZone = o.tokZone;
        f.tokAttr = o.tokAttr;
        f.deckCard = o.deckCard;
        f.deckCnt = o.deckCnt;
        System.arraycopy(o.scal, 0, f.scal, 0, RlSchema.N_SCAL);
        System.arraycopy(o.ctx, 0, f.ctx, 0, f.nCtx());
        f.candKind = m.kindA;
        f.candTok = m.tok;
        f.candCard = m.card;
        f.candTgt = m.tgt;
        f.candSlot = m.slot;
        f.candNum = m.num;
        f.candAbility = m.ability;
        f.candFlags = m.flagsA;
        f.slotTok = m.slotTok;
        if (o.version == 2) {
            f.R = o.R;
            f.F = o.F;
            f.Dr = o.Dr;
            f.tokBits = o.tokBits;
            f.relSrc = o.relSrc;
            f.relDst = o.relDst;
            f.relType = o.relType;
            f.relArg = o.relArg;
            f.relNum = o.relNum;
            f.factTok = o.factTok;
            f.factId = o.factId;
            f.factArg = o.factArg;
            f.factNum = o.factNum;
            f.restCard = o.restCard;
            f.restCnt = o.restCnt;
        }
        if (o.hasPriv) {
            f.privCard = o.privCard;
            f.privZone = o.privZone;
            f.privCnt = o.privCnt;
        }
        return f;
    }

    private void noteSent(final int seat, final int family, final RlCandidates.Menu m, final RlWire.Decide f,
            final short[] steps) {
        final Census cs = c(family);
        cs.sent++;
        if (m.sourceMissing) {
            srcMissing++;
        }
        cs.menuHist.merge(bucket(m.C(), false), 1, Integer::sum);
        if (m.mode == RlSchema.M_ASSIGN) {
            cs.slotHist.merge(bucket(m.S(), true), 1, Integer::sum);
        }
        if ((f.flags & RlWire.F_TRUNC_TOKENS) != 0) {
            truncTokens++;
        }
        final JsonArray row = new JsonArray();
        row.add(f.decIdx);
        row.add(seat);
        row.add(family);
        row.add(m.C());
        final JsonArray st = new JsonArray();
        for (short s : steps) {
            st.add(s);
        }
        row.add(st);
        dec.add(row);
        sent[seat]++;
        decIdx++;
    }

    private void noteVersion(final int seat, final String slot, final long version) {
        if (!slot.equals(lastSlot[seat]) || version != lastVersion[seat]) {
            lastSlot[seat] = slot;
            lastVersion[seat] = version;
            final JsonArray v = new JsonArray();
            v.add(decIdx - 1);
            v.add(seat);
            v.add(slot);
            v.add(version);
            versions.add(v);
        }
    }

    static String bucket(final int n, final boolean zero) {
        if (n <= 0) {
            return zero ? "0" : "1";
        }
        if (n <= 2) {
            return String.valueOf(n);
        }
        if (n <= 4) {
            return "3-4";
        }
        if (n <= 8) {
            return "5-8";
        }
        return "9+";
    }

    // ------------------------------------------------------------------------------------------------ refusals

    @Override
    public void onRefused(final Game g, final Player player, final String method, final String why) {
        if (g != game || method == null) {
            return;
        }
        final Integer d = lastAnswered.remove(method);
        final Integer d2 = lastAnswered2.remove(method);
        if (d == null) {
            return;
        }
        final Integer fam = lastFamily.get(method);
        okAnswers.merge(method, -1, Integer::sum);
        if (d2 != null) {
            overridden.add(d2);
        }
        imit.remove(d); // sdcc-imit-1111: a refused answer was not played
        if (d >= 0) {
            overridden.add(d);
            if (fam != null) {
                c(fam).refused++;
            }
        } else if (fam != null) {
            c(fam).autoRefused++;
        }
    }

    /** Answers the dud-cast guard overrode (lane live-ai-quality-1030): their dec_idx are also in {@code overridden}. */
    public int guardOverridden = 0;

    /**
     * Lane live-ai-quality-1030 (review of #159, S2-a): the dud-cast guard vetoed this seat's answer to {@code method} and
     * Forge AI (or a pass) decided instead. Its dec_idx joins {@code overridden} (GAME_END and the tape), as a refused
     * answer's does, so no record shows the vetoed answer as the action taken.
     */
    @Override
    public void onOverride(final Game g, final Player player, final String method, final String playedBy, final Object played) {
        if (g != game || method == null) {
            return;
        }
        final Integer d = lastAnswered.remove(method);
        final Integer d2 = lastAnswered2.remove(method);
        if (d2 != null) {
            overridden.add(d2);
        }
        if (d != null && d >= 0) {
            imit.remove(d); // sdcc-imit-1111: a vetoed answer was not played
            overridden.add(d);
            okAnswers.merge(method, -1, Integer::sum);
            guardOverridden++;
        }
    }

    // ------------------------------------------------------------------------------------------------ record mode

    @Override
    public void onEcho(final Game g, final Player player, final String method, final String kind,
            final JsonObject forgeAnswer, final Object forgeDecision) {
        if (g != game || voidReason != null || pending.isEmpty()) {
            return;
        }
        Pending p = null;
        for (Iterator<Pending> it = pending.iterator(); it.hasNext();) {
            final Pending x = it.next();
            if (x.method.equals(method) && x.player == player) {
                p = x;
                break;
            }
        }
        if (p == null) {
            return;
        }
        while (!pending.isEmpty()) {
            if (pending.pop() == p) {
                break;
            }
        }
        if (!observeOnly()) {
            echoed(g, p, forgeAnswer, forgeDecision);
            return;
        }
        // the seat's own echo-time work (TARGETS synthesis reads the chosen spell's targets) is isolated as the
        // bridge isolates its menu: scratch random stream, id counters put back
        final java.util.Random live = forge.util.MyRandom.getThreadRandom();
        final int[] snap = idValues();
        forge.util.MyRandom.setThreadRandom(new java.util.Random(0x0B5E47EL));
        try {
            echoed(g, p, forgeAnswer, forgeDecision);
        } finally {
            forge.util.MyRandom.setThreadRandom(live);
            restoreIds(snap);
        }
    }

    static int[] idValues() {
        final Object cap = forge.util.IdScope.capture();
        if (!(cap instanceof java.util.concurrent.atomic.AtomicInteger[])) {
            return null;
        }
        final java.util.concurrent.atomic.AtomicInteger[] a = (java.util.concurrent.atomic.AtomicInteger[]) cap;
        final int[] v = new int[a.length];
        for (int i = 0; i < a.length; i++) {
            v[i] = a[i].get();
        }
        return v;
    }

    static void restoreIds(final int[] v) {
        final Object cap = forge.util.IdScope.capture();
        if (v == null || !(cap instanceof java.util.concurrent.atomic.AtomicInteger[])) {
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger[] a = (java.util.concurrent.atomic.AtomicInteger[]) cap;
        for (int i = 0; i < a.length && i < v.length; i++) {
            a[i].set(v[i]);
        }
    }

    private void echoed(final Game g, final Pending p, final JsonObject forgeAnswer, final Object forgeDecision) {
        final RlCandidates.Menu m = p.menu;
        if (RlSchema.isTwoFrame(m.family)) {
            final Object[] two = m.fromEchoTwoFrame(forgeAnswer);
            if (two == null) {
                mapFailed.merge(m.family, 1, Integer::sum);
                return;
            }
            if (!sendRecord(p.seat, g, m, p.obs, (short[]) two[0])) {
                return;
            }
            final RlCandidates.Menu m2 = (RlCandidates.Menu) two[1];
            if (m2 != null && !m2.trivial && m2.unposable == null) {
                m2.bind(p.obs, feat, p.player);
                sendRecord(p.seat, g, m2, p.obs, (short[]) two[2]);
            } else if (m2 != null && m2.trivial) {
                c(m.family).trivial++;
            }
            return;
        }
        final short[] steps = m.fromEcho(forgeAnswer);
        if (steps == null) {
            mapFailed.merge(m.family, 1, Integer::sum);
        } else if (!sendRecord(p.seat, g, m, p.obs, steps)) {
            return;
        }
        if (m.family == RlSchema.F_PRIORITY && forgeDecision instanceof List && !((List<?>) forgeDecision).isEmpty()
                && ((List<?>) forgeDecision).get(0) instanceof SpellAbility) {
            final SpellAbility chosen = (SpellAbility) ((List<?>) forgeDecision).get(0);
            if (!recordTargets(p.seat, g, p.player, p.obs, chosen, "cast")) {
                return;
            }
        }
    }

    /** Record mode: one TARGETS row per targeting ability of {@code chosen}'s chain (Forge's targets). */
    private boolean recordTargets(final int seat, final Game g, final Player player, final RlFeaturizer.Obs obs,
            final SpellAbility chosen, final String origin) {
        final List<Object[]> rows = RlCandidates.targetsFromChosen(g, chosen);
        if (!rows.isEmpty() && !RlCandidates.stackAccepts(g, chosen)) {
            // Forge's stack will refuse this activation (some ability's targets break its own target count): a
            // per-game census note, so a reader can find the games where Forge's AI made an illegal activation
            note("forgeRefused." + origin);
        }
        for (Object[] t : rows) {
            final RlCandidates.Menu tm = (RlCandidates.Menu) t[0];
            final short[] ts = (short[]) t[1];
            tm.origin = origin;
            synthTargets++;
            c(RlSchema.F_TARGETS).asks++;
            note("targets." + origin + ".asks");
            if (tm.forgeIllegal != null) {
                // Forge's own answer is outside the legal action space (too few targets for the ability's own
                // count; Forge refuses the activation at the stack): no label exists, and the mapper did not fail
                note("targets." + origin + ".forgeIllegal");
                continue;
            }
            if (tm.offTargets) {
                note("targets." + origin + ".offTargets");
            }
            if (tm.unposable != null || ts == null) {
                mapFailed.merge(RlSchema.F_TARGETS, 1, Integer::sum);
                final String why = tm.unposable == null ? "other" : tm.unposable.startsWith("Forge's targets are not")
                        ? "nomatch" : tm.unposable.startsWith("Forge's targets break") ? "rules"
                        : tm.unposable.startsWith("SUBSET min") ? "fewOptions" : "other";
                note("targets." + origin + ".mapFail." + why);
                continue;
            }
            if (tm.trivial) {
                c(RlSchema.F_TARGETS).trivial++;
                note("targets." + origin + ".trivial");
                continue;
            }
            if (tm.C() > RlSchema.C_MAX) {
                forgeDecidedExtra.merge("capC:TARGETS", 1, Integer::sum);
                continue;
            }
            tm.bind(obs, feat, player);
            if (!sendRecord(seat, g, tm, obs, ts)) {
                return false;
            }
            note("targets." + origin + ".sent");
        }
        return true;
    }

    /**
     * Record mode: Forge's AI chose the targets of a triggered ability it put on the stack (no ask was raised). One
     * TARGETS row per targeting ability, observed now (isolated as the echo-time work is).
     */
    @Override
    public void onForgeTargeted(final Game g, final Player player, final String origin, final SpellAbility sa) {
        if (g != game || voidReason != null || g.isGameOver()) {
            return;
        }
        final int seat = seatOf(g, player);
        if (seat < 0 || seat >= roles.length || roles[seat] != Role.RECORD || sa == null) {
            return;
        }
        final boolean iso = observeOnly();
        final java.util.Random live = iso ? forge.util.MyRandom.getThreadRandom() : null;
        final int[] snap = iso ? idValues() : null;
        if (iso) {
            forge.util.MyRandom.setThreadRandom(new java.util.Random(0x0B5E47EL));
        }
        try {
            final RlFeaturizer.Obs ro = feat.observe(g, player, 0, priv);
            unkNames += ro.unknownNames;
            recordTargets(seat, g, player, ro, sa, origin);
        } finally {
            if (iso) {
                forge.util.MyRandom.setThreadRandom(live);
                restoreIds(snap);
            }
        }
    }

    private boolean sendRecord(final int seat, final Game g, final RlCandidates.Menu m, final RlFeaturizer.Obs obs,
            final short[] steps) {
        if (decIdx >= cfg.maxDecisions) {
            endGame("max_decisions");
            return false;
        }
        final RlWire.Decide f = frame(seat, g, m, obs);
        f.teacher = steps;
        try {
            ep.record(RlWire.encodeDecide(f));
        } catch (IOException | RuntimeException e) {
            fatal = "record: " + e;
            endGame("server_error");
            return false;
        }
        if (listener != null) {
            listener.onFrame(g, g.getRegisteredPlayers().get(seat), f, m, obs, steps, m.answer(steps));
        }
        noteSent(seat, m.family, m, f, steps);
        noteVersion(seat, "record", 0);
        return true;
    }

    // ------------------------------------------------------------------------------------------------ reports

    public JsonObject censusJson() {
        final JsonObject o = new JsonObject();
        for (Map.Entry<Integer, Census> e : census.entrySet()) {
            final Census cs = e.getValue();
            final JsonObject f = new JsonObject();
            f.addProperty("asks", cs.asks);
            f.addProperty("trivial", cs.trivial);
            f.addProperty("sent", cs.sent);
            final JsonObject h = new JsonObject();
            for (Map.Entry<String, Integer> b : cs.menuHist.entrySet()) {
                h.addProperty(b.getKey(), b.getValue());
            }
            f.add("menu_hist", h);
            if (!cs.slotHist.isEmpty()) {
                final JsonObject sh = new JsonObject();
                for (Map.Entry<String, Integer> b : cs.slotHist.entrySet()) {
                    sh.addProperty(b.getKey(), b.getValue());
                }
                f.add("slot_hist", sh);
            }
            if (cs.refused > 0) {
                f.addProperty("refused", cs.refused);
            }
            if (cs.autoRefused > 0) {
                f.addProperty("auto_refused", cs.autoRefused);
            }
            o.add(RlSchema.familyName(e.getKey()), f);
        }
        o.addProperty("unk_names", unkNames);
        o.addProperty("trunc_tokens", truncTokens);
        if (!mapFailed.isEmpty()) {
            final JsonObject mf = new JsonObject();
            for (Map.Entry<Integer, Integer> e : mapFailed.entrySet()) {
                mf.addProperty(RlSchema.familyName(e.getKey()), e.getValue());
            }
            o.add("map_failed", mf);
        }
        if (synthTargets > 0) {
            o.addProperty("synth_targets", synthTargets);
        }
        o.addProperty("src_missing", srcMissing);
        if (!notes.isEmpty()) {
            final JsonObject n = new JsonObject();
            for (Map.Entry<String, Integer> e : notes.entrySet()) {
                n.addProperty(e.getKey(), e.getValue());
            }
            o.add("notes", n);
        }
        return o;
    }

    public int mapFailedTotal() {
        int n = 0;
        for (int v : mapFailed.values()) {
            n += v;
        }
        return n;
    }
}
