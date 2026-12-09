package forge.interactive;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.collect.Lists;

import forge.LobbyPlayer;
import forge.bench.rl.RlReviewObserver;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.PlayerControllerHuman;

/**
 * GAME REVIEW (lane game-review-1010; off unless {@code -Dforge.interactive.review=<spec>}): the human seat of a
 * replayed live game, observed for its review ({@link RlReviewObserver}).
 *
 * <p>The seat's controller is {@link PlayerControllerHuman} with one addition: what the seat is shown (reveals) and what
 * it looks at to arrange (scry, surveil, an ordered move) is reported to the observer's seat knowledge, as
 * {@code PlayerControllerBridge} reports a bridged seat's to the RL seat. Every decision is the superclass's: the browser
 * (here, the journal) still answers every request.
 *
 * <p><b>The AI seat of a person's game</b> (wotc-demo lane, 2026-12-08): when the spec names {@code seat=<n>} and
 * {@code n} is not the human seat, the observer rides that AI seat instead, as it does on a watch table
 * ({@link RlReviewObserver#attachWatch}): the human seat keeps its own controller, the AI seat's frames are taken at
 * its priority decisions ({@code "at":"decision"}, ids {@code d0, d1, ...}, each followed by a {@code move} row), and
 * its AI controller reports its reveals and looks. The server still announces the person's requests to the observer
 * ({@code InteractiveGuiGame#setRequestObserver}), so the file also carries one {@code "at":"request"} frame per
 * request of the person, under the person's own request id ({@code r1, r2, ...}) and from the AI seat's side of the
 * table: what the AI seat held at the moment the person was asked. No spec without {@code seat=} is read differently,
 * and {@code seat=<the human seat>} is refused as before.
 */
final class InteractiveReview {
    private InteractiveReview() {
    }

    /** The review spec, or null (off). */
    static String spec() {
        final String v = System.getProperty("forge.interactive.review");
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** The review's search spec ({@code RlLiveSeat.Spec} format), or null. */
    static String searchSpec() {
        final String v = System.getProperty("forge.interactive.reviewSearch");
        return v == null || v.isBlank() ? null : v.trim();
    }

    /**
     * Seat the observed controller on {@code human} (created, not started) and attach the observer. The controller is
     * swapped before anything holds the first one (InteractiveMain reads it right after).
     */
    static RlReviewObserver install(final Game game, final Player human, final int humanSeat, final long seed)
            throws java.io.IOException {
        final Integer seat = observedSeat(spec());
        if (seat != null && seat != humanSeat) {
            // the AI seat of a person's game: observed as a watch table's AI seat is; the human seat is left as it is
            return RlReviewObserver.attachWatch(game, seed, spec(), searchSpec());
        }
        final RlReviewObserver observer = RlReviewObserver.attach(game, human, humanSeat, seed, spec(), searchSpec());
        final LobbyPlayer lp = human.getController().getLobbyPlayer();
        human.dangerouslySetController(new Controller(game, human, lp, observer));
        return observer;
    }

    /**
     * The spec's {@code seat=} value, or null when it names none (or is not a number: the observer refuses that spec
     * with its own message).
     */
    static Integer observedSeat(final String spec) {
        if (spec == null) {
            return null;
        }
        for (String kv : spec.split(",")) {
            final String[] p = kv.split("=", 2);
            if (p.length == 2 && "seat".equals(p[0].trim())) {
                try {
                    return Integer.valueOf(p[1].trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * lane forge-bot-tables-1011: a watch table's review. The observer attaches to the AI seat the spec's {@code seat=}
     * names (required here, refused for a human seat's review) and frames its priority decisions; its AI controller
     * reports the seat's reveals and looks ({@link forge.ai.PlayerControllerAi.KnowledgeHook}). Every decision is still
     * the AI's.
     */
    static RlReviewObserver installWatch(final Game game, final long seed) throws java.io.IOException {
        return RlReviewObserver.attachWatch(game, seed, spec(), searchSpec());
    }

    /** The human seat's controller, reporting reveals and looks to the review observer. */
    static final class Controller extends PlayerControllerHuman {
        private final RlReviewObserver observer;

        Controller(final Game game, final Player p, final LobbyPlayer lp, final RlReviewObserver observer) {
            super(game, p, lp);
            this.observer = observer;
        }

        @Override
        public void reveal(final CardCollectionView cards, final ZoneType zone, final Player owner, final String message,
                final boolean addSuffix) {
            if (cards != null) {
                observer.onReveal(Lists.newArrayList(cards), zone, owner);
            }
            super.reveal(cards, zone, owner, message, addSuffix);
        }

        @Override
        public void reveal(final List<CardView> cards, final ZoneType zone, final PlayerView owner, final String message,
                final boolean addSuffix) {
            if (cards != null) {
                final List<Card> found = Lists.newArrayList();
                for (CardView v : cards) {
                    final Card c = v == null ? null : getGame().findByView(v);
                    if (c != null) {
                        found.add(c);
                    }
                }
                Player own = null;
                for (Player p : getGame().getPlayers()) {
                    if (owner != null && p.getView() == owner) {
                        own = p;
                    }
                }
                observer.onReveal(found, zone, own);
            }
            super.reveal(cards, zone, owner, message, addSuffix);
        }

        @Override
        public ImmutablePair<CardCollection, CardCollection> arrangeForScry(final CardCollection topN) {
            if (topN != null) {
                observer.onLook(Lists.newArrayList(topN), ZoneType.Library);
            }
            return super.arrangeForScry(topN);
        }

        @Override
        public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(final CardCollection topN) {
            if (topN != null) {
                observer.onLook(Lists.newArrayList(topN), ZoneType.Library);
            }
            return super.arrangeForSurveil(topN);
        }

        @Override
        public CardCollectionView orderMoveToZoneList(final CardCollectionView cards, final ZoneType destinationZone,
                final SpellAbility source) {
            if (cards != null) {
                observer.onLook(Lists.newArrayList(cards), destinationZone);
            }
            return super.orderMoveToZoneList(cards, destinationZone, source);
        }
    }
}
