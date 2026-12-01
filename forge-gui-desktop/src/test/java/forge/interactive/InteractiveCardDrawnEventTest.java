package forge.interactive;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.testng.annotations.Test;

import com.google.common.eventbus.Subscribe;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.ai.AITest;
import forge.game.Game;
import forge.game.GameStage;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.event.GameEvent;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.player.PlayerControllerHuman;

/**
 * server-ops jar-draw-event-1130 (mtgx-44's handoff on the owner's report about the order of Kharak's effects): every
 * draw is a {@code card_drawn} event, an effect's as well as the draw step's, right after the drawn card's own
 * {@code zone_changed}. Before it, a draw was only an anonymous Library-to-Hand {@code zone_changed}, the same as a
 * search, so the client could not log "each player draws" at all.
 *
 * <p>Hidden information: the drawing seat gets the drawn card's id ({@code fids}); every other seat gets who drew and
 * how many, never the card. A search is not a draw, and the opening hands are not reported.</p>
 */
public class InteractiveCardDrawnEventTest extends AITest {

    private Game game;
    private Player seat0;
    private Player seat1;

    private void newGame() {
        game = initAndCreateGame();
        seat0 = game.getRegisteredPlayers().get(0);
        seat1 = game.getRegisteredPlayers().get(1);
        fillLibrary(seat0, 10);
        fillLibrary(seat1, 10);
    }

    /** Every event with a kind, encoded for both seats in order, card_drawn included as the bridge sends it. */
    private final class Recorder {
        final List<List<JsonObject>> events = List.of(new ArrayList<>(), new ArrayList<>());
        final InteractiveGameEvents.Moves[] moves =
                {new InteractiveGameEvents.Moves(), new InteractiveGameEvents.Moves()};
        final InteractiveGameEvents.Draws draws;

        Recorder() {
            draws = InteractiveGameEvents.Draws.attach(game);
            game.subscribeToEvents(this);
        }

        @Subscribe
        public void on(final GameEvent event) {
            final InteractiveGameEvents.Drawn drawn = draws.completedBy(event);
            final Player[] seats = {seat0, seat1};
            for (int i = 0; i < 2; i++) {
                final JsonObject o = InteractiveGameEvents.encode(event, game, seats[i].getView(), moves[i]);
                if (o.has("kind")) {
                    events.get(i).add(o);
                }
                if (drawn != null) {
                    events.get(i).add(InteractiveGameEvents.cardDrawn(drawn, game, seats[i].getView()));
                }
            }
        }

        List<JsonObject> of(final int viewer, final String kind) {
            final List<JsonObject> out = new ArrayList<>();
            for (JsonObject o : events.get(viewer)) {
                if (kind.equals(o.get("kind").getAsString())) {
                    out.add(o);
                }
            }
            return out;
        }
    }

    private void resolve(final String name, final Player caster) {
        final Card spell = addCardToZone(name, caster, ZoneType.Hand);
        final SpellAbility sa = spell.getFirstSpellAbility();
        sa.setActivatingPlayer(caster);
        AbilityUtils.resolve(sa);
    }

    /** The wire messages of a one-seat GUI bound to {@code seat}, as the browser receives them. */
    private static final class Wire extends OutputStream {
        final List<JsonObject> messages = new ArrayList<>();
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        @Override
        public synchronized void write(final int b) {
            if (b == '\n') {
                messages.add(JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject());
                line.reset();
            } else {
                line.write(b);
            }
        }

        synchronized List<JsonObject> events() {
            final List<JsonObject> out = new ArrayList<>();
            for (JsonObject m : messages) {
                if ("event".equals(m.get("type").getAsString()) && m.getAsJsonObject("event").has("kind")) {
                    out.add(m.getAsJsonObject("event"));
                }
            }
            return out;
        }
    }

    @Test(timeOut = 900000)
    public void anEffectDrawReachesTheWireAndOnlyTheDrawerGetsTheCard() {
        newGame();
        final Wire wire = new Wire();
        final PlayerControllerHuman controller = new PlayerControllerHuman(game, seat1, seat1.getLobbyPlayer());
        final InteractiveGuiGame gui = new InteractiveGuiGame(new InteractiveProtocol.Channel(
                new BufferedReader(new StringReader("")), new PrintStream(wire, true, StandardCharsets.UTF_8),
                "card-drawn-test"), 1);
        try {
            gui.bind(game, seat1, controller);
            gui.setGameView(game.getView());
            game.subscribeToEvents(gui);
            final List<Integer> ownTop = List.of(seat1.getCardsIn(ZoneType.Library).get(0).getId(),
                    seat1.getCardsIn(ZoneType.Library).get(1).getId());
            final List<Integer> oppTop = List.of(seat0.getCardsIn(ZoneType.Library).get(0).getId(),
                    seat0.getCardsIn(ZoneType.Library).get(1).getId());
            resolve("Vision Skeins", seat0); // "Each player draws two cards."
            final List<JsonObject> events = wire.events();
            final String all = events.toString();
            final List<Integer> ownFids = new ArrayList<>();
            int ownDraws = 0;
            int oppDraws = 0;
            for (int i = 0; i < events.size(); i++) {
                final JsonObject e = events.get(i);
                if (!"card_drawn".equals(e.get("kind").getAsString())) {
                    continue;
                }
                assertEquals(e.get("count").getAsInt(), 1, all);
                assertEquals(e.get("class").getAsString(), "CardDrawn", all);
                // right after the drawn card's own Library-to-Hand zone_changed, which stays exactly as it was
                assertTrue(i > 0, all);
                final JsonObject move = events.get(i - 1);
                assertEquals(move.get("kind").getAsString(), "zone_changed", all);
                assertEquals(move.get("fromZone").getAsString(), "Library", all);
                assertEquals(move.get("toZone").getAsString(), "Hand", all);
                final int seat = e.get("playerSeat").getAsInt();
                assertEquals(move.get("fromSeat").getAsInt(), seat, all);
                if (seat == 1) {
                    ownDraws++;
                    assertEquals(e.getAsJsonArray("fids").size(), 1, "the drawer gets its card's id: " + all);
                    final int fid = e.getAsJsonArray("fids").get(0).getAsInt();
                    assertEquals(move.get("fid").getAsInt(), fid, "the same card as its zone_changed: " + all);
                    ownFids.add(fid);
                } else {
                    oppDraws++;
                    assertEquals(seat, 0, all);
                    assertFalse(e.has("fids"), "the opponent's draw has no card id: " + e);
                    assertFalse(move.has("fid") || move.has("card"), "and its zone_changed stays anonymous: " + move);
                }
            }
            assertEquals(ownDraws, 2, all);
            assertEquals(oppDraws, 2, all);
            assertEquals(ownFids, ownTop, all);
            for (JsonObject e : events) {
                if (e.has("fid")) {
                    assertFalse(oppTop.contains(e.get("fid").getAsInt()), "an opponent's drawn card has no id: " + e);
                }
                if (e.has("fids")) {
                    for (var f : e.getAsJsonArray("fids")) {
                        assertFalse(oppTop.contains(f.getAsInt()), "an opponent's drawn card has no id: " + e);
                    }
                }
            }
        } finally {
            gui.close();
        }
    }

    @Test(timeOut = 900000)
    public void eachSeatGetsEveryDrawWithTheIdOnlyForItsOwn() {
        newGame();
        final Recorder rec = new Recorder();
        resolve("Vision Skeins", seat1);
        for (int viewer = 0; viewer < 2; viewer++) {
            final List<JsonObject> drawn = rec.of(viewer, "card_drawn");
            final String wire = rec.events.get(viewer).toString();
            // Forge draws one player's two cards, then the next player's
            assertEquals(drawn.size(), 4, wire);
            int own = 0;
            for (JsonObject d : drawn) {
                if (d.get("playerSeat").getAsInt() == viewer) {
                    own++;
                    assertEquals(d.getAsJsonArray("fids").size(), 1, wire);
                    final Card card = game.findById(d.getAsJsonArray("fids").get(0).getAsInt());
                    assertTrue(card.isInZone(ZoneType.Hand) && card.getOwner().getId()
                            == game.getRegisteredPlayers().get(viewer).getId(), wire);
                } else {
                    assertFalse(d.has("fids"), "no card id for the other seat's draw: " + d);
                    assertFalse(d.has("card"), d.toString());
                }
            }
            assertEquals(own, 2, wire);
        }
    }

    @Test(timeOut = 900000)
    public void theDrawStepsDrawIsACardDrawnToo() {
        newGame();
        final Recorder rec = new Recorder();
        final int top = seat0.getCardsIn(ZoneType.Library).get(0).getId();
        seat0.drawCard(); // the turn-based draw is this same call with no cause
        assertEquals(rec.of(0, "card_drawn").size(), 1, rec.events.get(0).toString());
        assertEquals(rec.of(0, "card_drawn").get(0).getAsJsonArray("fids").get(0).getAsInt(), top);
        assertEquals(rec.of(1, "card_drawn").size(), 1, rec.events.get(1).toString());
        assertEquals(rec.of(1, "card_drawn").get(0).get("playerSeat").getAsInt(), 0);
        assertFalse(rec.of(1, "card_drawn").get(0).has("fids"));
    }

    @Test(timeOut = 900000)
    public void aMoveFromLibraryToHandThatIsNotADrawIsNoCardDrawn() {
        newGame();
        final Recorder rec = new Recorder();
        final Card fetched = seat0.getCardsIn(ZoneType.Library).get(3);
        game.getAction().moveToHand(fetched, null); // a search's move: Library to Hand, no draw
        assertEquals(rec.of(0, "zone_changed").size(), 1, rec.events.get(0).toString());
        assertTrue(rec.of(0, "card_drawn").isEmpty(), rec.events.get(0).toString());
        assertTrue(rec.of(1, "card_drawn").isEmpty(), rec.events.get(1).toString());
        // a draw right after it is still reported, and only once
        seat0.drawCard();
        assertEquals(rec.of(0, "card_drawn").size(), 1, rec.events.get(0).toString());
    }

    @Test(timeOut = 900000)
    public void drawsBeforeTheGameStartsAreNotReported() {
        newGame();
        final Recorder rec = new Recorder();
        game.setAge(GameStage.Mulligan);
        seat0.drawCards(2); // an opening hand: Forge does not count it as drawn
        assertTrue(rec.of(0, "card_drawn").isEmpty(), rec.events.get(0).toString());
        assertEquals(rec.of(0, "zone_changed").size(), 2, rec.events.get(0).toString());
        game.setAge(GameStage.Play);
        seat0.drawCard();
        assertEquals(rec.of(0, "card_drawn").size(), 1, rec.events.get(0).toString());
    }
}
