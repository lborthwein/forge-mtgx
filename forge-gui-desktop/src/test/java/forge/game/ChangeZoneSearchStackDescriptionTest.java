package forge.game;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.AITest;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Owner report 2026-12-05T02-35-18 (Boseiju, Who Endures, activated by the AI on the owner's land): the stack said
 * "Default Forge searches Browser Player library for a Land.hasABasicLandType card". The game resolved correctly, the
 * targeted land's controller was asked and chose; only the text was wrong in two ways:
 * <ul>
 * <li>the searcher: with no {@code Chooser$}, {@code ChangeZoneEffect.changeHiddenOriginResolve} makes each
 * {@code DefinedPlayer$} fetcher the decider for their own library, while the stack text named the activator;</li>
 * <li>the filter: Boseiju's {@code ChangeType$ Land.hasABasicLandType} had no {@code ChangeTypeDesc$}, and
 * {@code Lang.buildValidDesc} prints an unknown property raw.</li>
 * </ul>
 * A plain self-search (a fetch land) and a targeted search without {@code DefinedPlayer$} (the activator searches the
 * target's library, as resolution does) keep their text.
 */
public class ChangeZoneSearchStackDescriptionTest extends AITest {

    private static SpellAbility abilityOf(Card c, ApiType api) {
        for (SpellAbility sa : c.getSpellAbilities()) {
            if (sa.getApi() == api) {
                return sa;
            }
        }
        throw new AssertionError("no " + api + " ability on " + c.getName());
    }

    @Test
    public void boseijuNamesTheTargetedControllerAsSearcherAndReadsItsFilter() {
        Game game = initAndCreateGame();
        Player them = game.getPlayers().get(0);
        Player me = game.getPlayers().get(1);
        Card rock = addCard("Sol Ring", them);
        Card boseiju = addCardToZone("Boseiju, Who Endures", me, ZoneType.Hand);
        SpellAbility sa = abilityOf(boseiju, ApiType.Destroy);
        sa.setActivatingPlayer(me);
        sa.getTargets().add(rock);
        String d = sa.getStackDescription();
        System.out.println("[stack-text] boseiju: " + d);
        AssertJUnit.assertTrue(d, d.endsWith(". (OPTIONAL) " + them.getName() + " searches their library for a land card with a basic land type, "
                + "puts it onto the battlefield, then shuffles."));
        AssertJUnit.assertFalse(d, d.contains(me.getName() + " searches"));
        AssertJUnit.assertFalse(d, d.contains("hasABasicLandType"));
    }

    @Test
    public void aFetchLandSelfSearchIsUnchanged() {
        Game game = initAndCreateGame();
        Player me = game.getPlayers().get(1);
        Card delta = addCard("Polluted Delta", me);
        SpellAbility sa = abilityOf(delta, ApiType.ChangeZone);
        sa.setActivatingPlayer(me);
        String d = sa.getStackDescription();
        System.out.println("[stack-text] delta: " + d);
        AssertJUnit.assertTrue(d, d.endsWith(" - " + me.getName() + " searches their library for an Island or Swamp card, "
                + "puts it onto the battlefield, then shuffles."));
    }

    @Test
    public void aTargetedSearchWithoutDefinedPlayerStillNamesTheActivator() {
        Game game = initAndCreateGame();
        Player them = game.getPlayers().get(0);
        Player me = game.getPlayers().get(1);
        Card qs = addCardToZone("Quiet Speculation", me, ZoneType.Hand);
        SpellAbility sa = abilityOf(qs, ApiType.ChangeZone);
        sa.setActivatingPlayer(me);
        sa.getTargets().add(them);
        String d = sa.getStackDescription();
        System.out.println("[stack-text] quiet-speculation: " + d);
        AssertJUnit.assertTrue(d, d.contains(" - " + me.getName() + " searches " + them.getName() + " library for "));
    }
}
