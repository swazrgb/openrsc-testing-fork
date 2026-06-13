package com.openrsc.server.plugins.authentic.commands;

import com.openrsc.server.constants.BoundaryId;
import com.openrsc.server.constants.SceneryId;
import com.openrsc.server.constants.Skill;
import com.openrsc.server.model.Point;
import com.openrsc.server.model.container.Inventory;
import com.openrsc.server.model.container.Item;
import com.openrsc.server.model.entity.GameObject;
import com.openrsc.server.model.entity.player.Player;
import com.openrsc.server.model.world.World;
import com.openrsc.server.model.world.region.Region;
import com.openrsc.server.plugins.triggers.CommandTrigger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only fixture commands. Bundled here (rather than in {@code Admins.java})
 * so they're trivial to find / delete, and so changes to canonical admin
 * commands don't conflict with this. Wired into the plugin handler purely by
 * implementing {@code CommandTrigger}; nothing else to register.
 *
 * <p>Intended for the integration-tests harness — one round-trip replaces
 * five separate {@code ::tp}/{@code ::wipeinventory}/{@code ::setstats}/
 * {@code ::item} commands. Atomic in the sense that the whole thing
 * executes in the tick that processed the command packet, so a test can
 * assert on the resulting world state on the very next tick.
 */
public final class TestSetup implements CommandTrigger {

    // {listedId, x, y, direction} — see step 5 in onCommand for semantics.
    private static final int[][] OBSTACLES_TO_CLOSE = {
        {59, 135, 630, 4},
        {60, 152, 615, 2},
        {59, 158, 614, 2},
        {1,  159, 617, 0},
        {60, 158, 612, 6},
        {1,  166, 604, 0},
        {1,  219, 616, 3},
        {1,  215, 618, 0},
		{60, 114, 608, 4},
		{1, 133, 525, 1}
    };

    @Override
    public boolean blockCommand(Player player, String command, String[] args) {
        return player.isAdmin() && command.equalsIgnoreCase("testreset");
    }

    @Override
    public void onCommand(Player player, String command, String[] args) {
        // Usage: ::testreset <x> <y> <statLevel> [itemId|itemId*amount] ...
        //
        //   ::testreset 122 648 50                  tp Lumbridge, wipe inv, all stats 50
        //   ::testreset 122 648 99 373*5            also give 5 raw shrimps
        //   ::testreset 122 648 50 1263 4 10*1000   bronze axe (1), logs (1), 1000 coins
        if (args.length < 3) {
            player.message("@red@testreset: <x> <y> <statLevel> [itemId|itemId*amount] ...");
            return;
        }

        final int x, y, level;
        try {
            x = Integer.parseInt(args[0]);
            y = Integer.parseInt(args[1]);
            level = Integer.parseInt(args[2]);
        } catch (NumberFormatException e) {
            player.message("@red@testreset: x, y, statLevel must be integers");
            return;
        }

        int statCap = player.getWorld().getServer().getConfig().PLAYER_LEVEL_LIMIT;
        if (level < 1 || level > statCap) {
            player.message("@red@testreset: statLevel must be 1.." + statCap);
            return;
        }

        // 1. Teleport.
        player.teleport(x, y, false);

        // 2. Wipe inventory.
        synchronized (player.getCarriedItems().getInventory()) {
            while (player.getCarriedItems().getInventory().size() > 0) {
                Item item = player.getCarriedItems().getInventory().get(0);
                player.getCarriedItems().remove(item);
            }
        }

        // 2b. Wipe bank. Last slot first so each remove's client update
        //     (single-slot delta, opcode 249) carries a slot index that is
        //     still valid on the client's copy. want_custom_banks is off on
        //     the test configs, so updateBankItem never falls into its
        //     showBank quickfix (which would pop the bank screen open).
        int bankWiped = 0;
        while (player.getBank().size() > 0) {
            Item item = player.getBank().get(player.getBank().size() - 1);
            player.getBank().remove(item.getCatalogId(), item.getAmount(), true);
            bankWiped++;
        }

        // 3. Set every skill (both current and max). Mirrors what
        //    Admins.beastmode does for the combat skills, but applied
        //    to all skills. Hits floors at 10 — that's the authentic
        //    RSC minimum (a fresh character has Hits=10 even with every
        //    other skill at 1), and dropping below 10 makes the bot
        //    unable to survive a single hit from any NPC.
        int skillCount = player.getWorld().getServer().getConstants().getSkills().getSkillsCount();
        int hitsId = Skill.HITS.id();
        for (int skillId = 0; skillId < skillCount; skillId++) {
            int target = skillId == hitsId ? Math.max(level, 10) : level;
            player.getSkills().setLevelTo(skillId, target);
            player.getSkills().setLevel(skillId, target);
        }
        // Re-derive combat level after touching the underlying stats —
        // otherwise the displayed combat won't reflect the new max levels
        // until the next save/reload.
        player.getSkills().sendUpdateAll();

        // 4. Spawn requested items into the inventory.
        for (int i = 3; i < args.length; i++) {
            int id, amount;
            try {
                int star = args[i].indexOf('*');
                if (star >= 0) {
                    id = Integer.parseInt(args[i].substring(0, star));
                    amount = Integer.parseInt(args[i].substring(star + 1));
                } else {
                    id = Integer.parseInt(args[i]);
                    amount = 1;
                }
            } catch (NumberFormatException e) {
                player.message("@red@testreset: bad item spec '" + args[i] + "' (expected <id> or <id>*<amount>)");
                continue;
            }
            if (id < 0 || amount <= 0) continue;

            // Stackable items take a single Item with amount. Non-stackable
            // items must be added one slot at a time — Inventory.add with
            // amount>1 on a non-stackable creates a single fake "stack"
            // that the inventory packet then refuses to render. Mirrors
            // what ::item does in Admins.java:958-971.
            boolean stackable = player.getWorld().getServer()
                    .getEntityHandler().getItemDef(id).isStackable();
            if (stackable) {
                player.getCarriedItems().getInventory().add(new Item(id, amount));
            } else {
                int slotsLeft = Inventory.MAX_SIZE
                        - player.getCarriedItems().getInventory().size();
                int n = Math.min(amount, slotsLeft);
                for (int j = 0; j < n; j++) {
                    player.getCarriedItems().getInventory().add(new Item(id, 1));
                }
            }
        }

        // 5. Reset fatigue to 0. Fatigue is saved to the player profile on
        //    logout and restored on login, so it leaks across tests that share
        //    an account on a reused fork: a prior skilling test leaves the
        //    account fatigued, the next test logs in still fatigued, and any
        //    FatigueManager-wrapped script burns ticks sleeping it off before
        //    it can act. That sleep lands inside tick-budget benchmarks
        //    (SmelterInventoryDrainIT measured a 10-tick sleep at fatigue ~50,
        //    blowing its 53-tick budget) as a load-correlated flake. testreset
        //    is the fixture clean-slate, so it zeroes fatigue like it zeroes
        //    stats/inventory; fatigue-specific tests set what they need after.
        player.setFatigue(0);

        // 6. Reset Falador castle internal wall-doors (F1 + F2) to closed.
        //    Pathfinder regression test cycles those floors and must start
        //    from a known door state; players from previous sessions may have
        //    left doors open. Scope is intentionally narrow — full-world door
        //    reset is overkill for the integration-test harness this serves.
        World world = player.getWorld();
        int closedCount = closeFaladorCastleDoors(world);
        // Lumbridge castle gate (uses bank-door art) and a wooden gate near Draynor.
        if (closeSceneryAt(world, 128, 658,
                SceneryId.DOOR_BANK_OPEN.id(), SceneryId.DOOR_BANK_CLOSED.id())) closedCount++;
        if (closeSceneryAt(world, 274, 603,
                SceneryId.GATE_WOODEN_GENERIC_OPEN.id(), SceneryId.GATE_WOODEN_GENERIC_CLOSED.id())) closedCount++;
        // Draynor / Lumbridge approach doors + gates that participate in
        // pathfinder tests. List was captured from a world dump; entries are
        // {listedId, x, y, direction}. Id only selects the pair (1/2 = boundary
        // door, 59/60 = wooden gate scenery) — the closer is idempotent and
        // works regardless of current open/closed state.
        for (int[] e : OBSTACLES_TO_CLOSE) {
            int listedId = e[0], x2 = e[1], y2 = e[2], dir = e[3];
            if (listedId == BoundaryId.DOORFRAME.id() || listedId == BoundaryId.DOOR.id()) {
                if (closeBoundaryAt(world, x2, y2, dir,
                        BoundaryId.DOORFRAME.id(), BoundaryId.DOOR.id())) closedCount++;
            } else if (listedId == SceneryId.GATE_WOODEN_GENERIC_OPEN.id()
                    || listedId == SceneryId.GATE_WOODEN_GENERIC_CLOSED.id()) {
                if (closeSceneryAt(world, x2, y2,
                        SceneryId.GATE_WOODEN_GENERIC_OPEN.id(),
                        SceneryId.GATE_WOODEN_GENERIC_CLOSED.id())) closedCount++;
            }
        }

        // 7. Reset quest stages + quest/gameplay cache flags to fresh-account
        //    defaults. Quest stages persist across testreset otherwise, and a
        //    completed quest left by an earlier test flips server dialog flows
        //    (e.g. the Al Kharid border guard waves quest finishers through
        //    for free, breaking toll-fare assertions). updateQuestStage pushes
        //    a SEND_QUESTS incremental per quest, so a custom client observes
        //    the reset within the same tick as the teleport above.
        int questsReset = 0;
        for (Integer questId : new ArrayList<>(player.getQuestStages().keySet())) {
            if (player.getQuestStage(questId) != 0) {
                player.updateQuestStage(questId, 0);
                questsReset++;
            }
        }
        int flagsReset = resetCacheFlags(player);

        player.message("@gre@testreset OK: at (" + x + "," + y + "), all stats " + level
                + ", " + player.getCarriedItems().getInventory().size() + " inv slots used"
                + ", " + bankWiped + " bank slots wiped"
                + ", " + closedCount + " obstacles closed"
                + ", " + questsReset + " quests + " + flagsReset + " flags reset");
    }

    /**
     * Account-scoped cache keys that survive {@code ::testreset}. Everything
     * else in the player cache is quest progress (garv_door, leverA..F,
     * crandor_shortcut, gang_choice_*, railone..railsix, ...) or gameplay
     * volatiles (poisoned, skull_remaining, charge_remaining, last_death)
     * that a test fixture wants back at defaults. The keep-list covers the
     * keys the server core reads for login/session/account behaviour —
     * wiping those would change client settings, drop bank pins, or
     * re-trigger appearance setup.
     */
    private static final String[] KEEP_FLAGS_EXACT = {
        "bank_pin", "client_version", "openpk_points", "onexp_mode",
        "tutorial", "tutorial_appearance",
        "global_mute", "shadow_mute",
        "p_block_invites", "party_block_invites",
    };
    private static final String[] KEEP_FLAGS_PREFIX = {
        "setting_", "want_", "show_",
    };

    private int resetCacheFlags(Player player) {
        List<String> toRemove = new ArrayList<>();
        outer:
        for (String key : player.getCache().getCacheMap().keySet()) {
            for (String keep : KEEP_FLAGS_EXACT) {
                if (key.equals(keep)) continue outer;
            }
            for (String prefix : KEEP_FLAGS_PREFIX) {
                if (key.startsWith(prefix)) continue outer;
            }
            toRemove.add(key);
        }
        for (String key : toRemove) {
            player.getCache().remove(key);
        }
        return toRemove.size();
    }

    private boolean closeSceneryAt(World world, int x, int y, int openId, int closedId) {
        Point loc = Point.location(x, y);
        Region region = world.getRegionManager().getRegion(loc);
        GameObject obj = region.getGameObject(loc);
        if (obj == null || obj.getID() != openId) return false;
        world.replaceGameObject(obj,
                new GameObject(world, loc, closedId, obj.getDirection(), obj.getType()));
        return true;
    }

    private boolean closeBoundaryAt(World world, int x, int y, int direction, int openId, int closedId) {
        Point loc = Point.location(x, y);
        Region region = world.getRegionManager().getRegion(loc);
        GameObject obj = region.getWallGameObject(loc, direction);
        if (obj == null || obj.getID() != openId) return false;
        world.replaceGameObject(obj,
                new GameObject(world, loc, closedId, obj.getDirection(), obj.getType()));
        return true;
    }

    /**
     * Swap every open Falador castle wall-door ({@link BoundaryId#DOORFRAME})
     * back to its closed counterpart ({@link BoundaryId#DOOR}) on floors 1 and 2.
     * Returns the number of doors swapped.
     *
     * <p>Castle bounding boxes (each floor is +944 Y from the one below):
     *   <ul>
     *     <li>F1: X∈[285,345], Z∈[1465,1525] — covers the (318,1507) pathfinder target</li>
     *     <li>F2: X∈[285,345], Z∈[2410,2475] — covers (304,2451) and (317,2455)</li>
     *   </ul>
     */
    private int closeFaladorCastleDoors(World world) {
        int closed = 0;
        ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, Region>> regions =
                world.getRegionManager().getRegions();
        // Copy first to avoid concurrent-modification on replaceGameObject
        // (it unregisters then registers — touches the region's object list).
        List<GameObject> openDoors = new ArrayList<>();
        for (ConcurrentHashMap<Integer, Region> col : regions.values()) {
            for (Region region : col.values()) {
                synchronized (region.getGameObjects()) {
                    for (GameObject obj : region.getGameObjects()) {
                        if (!obj.isBoundary()) continue;
                        if (obj.getID() != BoundaryId.DOORFRAME.id()) continue;
                        Point loc = obj.getLocation();
                        if (loc.getX() < 285 || loc.getX() > 345) continue;
                        int z = loc.getY();
                        boolean inF1 = z >= 1465 && z <= 1525;
                        boolean inF2 = z >= 2410 && z <= 2475;
                        if (!inF1 && !inF2) continue;
                        openDoors.add(obj);
                    }
                }
            }
        }
        for (GameObject open : openDoors) {
            world.replaceGameObject(open,
                    new GameObject(open.getWorld(), open.getLocation(),
                            BoundaryId.DOOR.id(), open.getDirection(), open.getType()));
            closed++;
        }
        return closed;
    }
}
