package com.openrsc.server.plugins.authentic.commands;

import com.openrsc.server.constants.BoundaryId;
import com.openrsc.server.constants.SceneryId;
import com.openrsc.server.constants.Skill;
import com.openrsc.server.event.SingleEvent;
import com.openrsc.server.model.Point;
import com.openrsc.server.model.container.Inventory;
import com.openrsc.server.model.container.Item;
import com.openrsc.server.external.GameObjectLoc;
import com.openrsc.server.model.entity.GameObject;
import com.openrsc.server.model.entity.npc.Npc;
import com.openrsc.server.model.entity.player.Player;
import com.openrsc.server.model.world.World;
import com.openrsc.server.model.world.region.Region;
import com.openrsc.server.plugins.triggers.CommandTrigger;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only fixture commands. Bundled here (rather than in {@code Admins.java})
 * so they're trivial to find / delete, and so changes to canonical admin
 * commands don't conflict with this. Wired into the plugin handler purely by
 * implementing {@code CommandTrigger}; nothing else to register.
 *
 * <p>Intended for the integration-tests harness. {@code ::testreset} takes a
 * single JSON object and applies an entire fixture in the one tick that
 * processes the command packet, so a test can assert on the resulting world
 * state on the very next tick. One round-trip replaces a whole burst of
 * {@code ::tp}/{@code ::wipeinventory}/{@code ::setstats}/{@code ::item}/
 * {@code ::bankitem}/{@code ::queststage}/{@code ::setcachekey} commands — and
 * sidesteps the per-tick admin-command batching that silently drops the middle
 * of three rapid commands.
 *
 * <p>Wire format (compact JSON, no whitespace, so it survives the command
 * handler's {@code split(" ")}; the handler re-joins defensively). All fields
 * are optional:
 * <pre>
 * {
 *   "reset":   true,                 // default true: run the clean-slate baseline first
 *   "tp":      [x, z],
 *   "stats":   50,                   // every skill (max + current) to this level
 *   "skills":  {"fishing": 30},      // per-skill max+current overrides (name or id key)
 *   "xp":      {"fishing": 0},       // per-skill experience set
 *   "cur":     {"hits": 5},          // current level below max (e.g. simulate drain)
 *   "inv":     [[id, amt], [id]],    // amt optional, default 1
 *   "bank":    [[id, amt]],
 *   "quests":  {"17": 3},            // questId -> stage
 *   "done":    [11, 17],             // questIds -> sendQuestComplete (completed flag + QP)
 *   "cache":   {"invisible": true},  // bool / int / string cache values
 *   "fatigue": 0,                    // percent 0..100 (matches ::fatigue units)
 *   "spawnNpc":[[id, radius, time]], // spawns at the player's (post-tp) tile
 *   "removeNpc":[serverIndex, ...],  // by live NPC instance index
 *   "addScenery":[[id, x, z]],       // absolute tiles (x,z optional -> player tile)
 *   "removeScenery":[[x, z]],
 *   "ack":     "ack7"                // echoed back in the completion message as [ack:ack7]
 * }
 * </pre>
 *
 * <p>When {@code reset} is false the clean slate is skipped and only the present
 * fields are applied, so the same command can be fired mid-test (e.g. to bulk
 * spawn scenery / top up inventory) without disturbing existing state. Either
 * way the completion {@code @gre@testreset OK ...} message is emitted LAST, so
 * on the wire it follows every state-update packet from this tick — a client
 * that blocks on the {@code [ack:...]} token is guaranteed to see consistent
 * world state once it arrives.
 */
public final class TestSetup implements CommandTrigger {

    // {listedId, x, y, direction} — see closeTestObstacles for semantics.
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
        return player.isAdmin()
            && (command.equalsIgnoreCase("testreset")
                || command.equalsIgnoreCase("setcachekey"));
    }

    @Override
    public void onCommand(Player player, String command, String[] args) {
        if (command.equalsIgnoreCase("setcachekey")) {
            onSetCacheKey(player, args);
            return;
        }
        onTestReset(player, args);
    }

    /**
     * Set one or more boolean player-cache keys to {@code true}. Retained for
     * any caller that still wants the standalone form; {@code ::testreset}'s
     * {@code "cache"} field is the preferred path and supports typed values.
     *
     * <p>Usage: {@code ::setcachekey <key> [<key> ...]}.
     */
    private void onSetCacheKey(Player player, String[] args) {
        if (args.length < 1) {
            player.message("@red@setcachekey: <key> [<key> ...]");
            return;
        }
        for (String key : args) {
            player.getCache().store(key, true);
        }
        player.message("@gre@setcachekey OK: " + String.join(", ", args) + " = true");
    }

    private void onTestReset(Player player, String[] args) {
        if (args.length < 1) {
            player.message("@red@testreset: expects a single JSON object, e.g. {\"tp\":[122,648],\"stats\":50}");
            return;
        }

        // Compact JSON arrives whitespace-free as a single arg; re-join defensively
        // in case anything split it.
        final JSONObject json;
        try {
            json = new JSONObject(String.join(" ", args).trim());
        } catch (JSONException e) {
            player.message("@red@testreset: invalid JSON: " + e.getMessage());
            return;
        }

        final World world = player.getWorld();
        final boolean doReset = json.optBoolean("reset", true);

        int bankWiped = 0, closedCount = 0, questsReset = 0, flagsReset = 0, websRestored = 0;

        // ---- clean-slate baseline (only when reset) ----
        if (doReset) {
            wipeInventory(player);
            bankWiped = wipeBank(player);
            // Fatigue is profile-saved on logout and restored on login, so it leaks
            // across tests sharing an account on a reused fork; zero it as part of the
            // clean slate (a "fatigue" field below sets a specific value if needed).
            player.setFatigue(0);
            // Poison is a live event plus a cache key; cure() stops the event, drops
            // the attribute and removes the key in one shot. Idempotent when unpoisoned.
            player.cure();
            closedCount = closeTestObstacles(world);
            questsReset = resetQuestStages(player);
            flagsReset = resetCacheFlags(player);
            websRestored = restoreWebs(world);
        }

        // ---- apply present fields (additive, on top of the clean slate) ----

        // Teleport first so player-relative geometry resolves against the new position.
        if (json.has("tp")) {
            JSONArray tp = json.getJSONArray("tp");
            player.teleport(tp.getInt(0), tp.getInt(1), false);
        }

        boolean touchedSkills = false;
        // All skills (max + current). Hits floors at 10 — the authentic RSC minimum.
        if (json.has("stats")) {
            applyAllStats(player, json.getInt("stats"));
            touchedSkills = true;
        }
        // Per-skill max+current overrides.
        if (json.has("skills")) {
            applySkillLevels(player, json.getJSONObject("skills"));
            touchedSkills = true;
        }
        // Per-skill experience.
        if (json.has("xp")) {
            applySkillXp(player, json.getJSONObject("xp"));
            touchedSkills = true;
        }
        // Current level below max (after max is set, so it clamps correctly).
        if (json.has("cur")) {
            applyCurrentLevels(player, json.getJSONObject("cur"));
            touchedSkills = true;
        }
        if (touchedSkills) {
            player.getSkills().sendUpdateAll();
        }

        int invAdded = json.has("inv") ? addInventoryItems(player, json.getJSONArray("inv")) : 0;
        int bankAdded = json.has("bank") ? addBankItems(player, json.getJSONArray("bank")) : 0;

        int questsSet = json.has("quests") ? applyQuestStages(player, json.getJSONObject("quests")) : 0;
        int questsDone = json.has("done") ? applyQuestComplete(player, json.getJSONArray("done")) : 0;
        // Sync the stored quest-point counter from the (possibly just-changed) quest stages. Doors
        // like the Champions' Guild gate read player.getQuestPoints() (the stored counter), not the
        // derived total — so setting a quest's stage to -1 via "quests" must refresh it here, or the
        // gate stays shut. calculateQuestPoints() recomputes from completed stages with no reward
        // side effects (unlike sendQuestComplete). Always run: resetQuestStages may have zeroed some.
        if (doReset || questsSet > 0 || questsDone > 0) {
            player.calculateQuestPoints();
        }

        int cacheSet = json.has("cache") ? applyCache(player, json.getJSONObject("cache")) : 0;

        if (json.has("fatigue")) {
            // Percent (0..100), matching the ::fatigue admin command's units (raw = percent * 1500).
            int pct = Math.max(0, Math.min(100, json.getInt("fatigue")));
            player.setFatigue(pct * 1500);
        }

        int npcsSpawned = json.has("spawnNpc") ? applySpawnNpc(player, json.getJSONArray("spawnNpc")) : 0;
        int npcsRemoved = json.has("removeNpc") ? applyRemoveNpc(player, json.getJSONArray("removeNpc")) : 0;
        int sceneryAdded = json.has("addScenery") ? applyAddScenery(player, json.getJSONArray("addScenery")) : 0;
        int sceneryRemoved = json.has("removeScenery") ? applyRemoveScenery(player, json.getJSONArray("removeScenery")) : 0;

        // ---- completion message (carries the ack token) ----
        String ack = json.has("ack") ? json.getString("ack") : null;
        StringBuilder msg = new StringBuilder("@gre@testreset OK");
        if (ack != null) {
            msg.append(" [ack:").append(ack).append("]");
        }
        msg.append(doReset ? " (reset)" : " (additive)");
        if (doReset) {
            msg.append(" wiped ").append(bankWiped).append(" bank, closed ").append(closedCount)
               .append(" obstacles, reset ").append(questsReset).append(" quests + ")
               .append(flagsReset).append(" flags, restored ").append(websRestored).append(" webs;");
        }
        msg.append(" inv+").append(invAdded).append(" bank+").append(bankAdded)
           .append(" quests=").append(questsSet).append(" done=").append(questsDone)
           .append(" cache=").append(cacheSet)
           .append(" npc+").append(npcsSpawned).append("/-").append(npcsRemoved)
           .append(" scenery+").append(sceneryAdded).append("/-").append(sceneryRemoved);
        final String summary = msg.toString();

        // Ordering guarantee for the blocking client: the teleport's new position rides out in this
        // tick's sendUpdates (step 8 of the server tick), but a message queued here goes out during
        // incoming-packet processing (step 4.1) — i.e. BEFORE the position on the wire. If we want a
        // client to block on the ack and then read consistent coords, the ack must arrive AFTER the
        // position sync. So when an ack token is present, defer the message by one tick (a 0-delay
        // event fires at the next tick's step 1, flushed after this tick's position update). Without
        // an ack (manual/no-wait use) send it immediately.
        if (ack != null) {
            World ackWorld = world;
            player.getWorld().getServer().getGameEventHandler().add(
                new SingleEvent(ackWorld, null, 0, "testreset ack") {
                    @Override
                    public void action() {
                        player.message(summary);
                    }
                });
        } else {
            player.message(summary);
        }
    }

    // ---------------------------------------------------------------------
    // Clean-slate helpers
    // ---------------------------------------------------------------------

    private void wipeInventory(Player player) {
        synchronized (player.getCarriedItems().getInventory()) {
            while (player.getCarriedItems().getInventory().size() > 0) {
                Item item = player.getCarriedItems().getInventory().get(0);
                player.getCarriedItems().remove(item);
            }
        }
    }

    /**
     * Wipe the bank, last slot first so each remove's single-slot delta (opcode
     * 249) carries a slot index still valid on the client's copy. Returns the
     * number of slots wiped.
     */
    private int wipeBank(Player player) {
        int bankWiped = 0;
        while (player.getBank().size() > 0) {
            Item item = player.getBank().get(player.getBank().size() - 1);
            player.getBank().remove(item.getCatalogId(), item.getAmount(), true);
            bankWiped++;
        }
        return bankWiped;
    }

    private int resetQuestStages(Player player) {
        int questsReset = 0;
        for (Integer questId : new ArrayList<>(player.getQuestStages().keySet())) {
            if (player.getQuestStage(questId) != 0) {
                player.updateQuestStage(questId, 0);
                questsReset++;
            }
        }
        return questsReset;
    }

    /**
     * Reset the test-relevant doors/gates to closed: Falador castle internal
     * wall-doors (F1 + F2), the Lumbridge castle gate, a wooden gate near
     * Draynor, plus the {@link #OBSTACLES_TO_CLOSE} list captured from a world
     * dump. Closers are idempotent. Returns the number of obstacles closed.
     */
    private int closeTestObstacles(World world) {
        int closedCount = closeFaladorCastleDoors(world);
        if (closeSceneryAt(world, 128, 658,
                SceneryId.DOOR_BANK_OPEN.id(), SceneryId.DOOR_BANK_CLOSED.id())) closedCount++;
        if (closeSceneryAt(world, 274, 603,
                SceneryId.GATE_WOODEN_GENERIC_OPEN.id(), SceneryId.GATE_WOODEN_GENERIC_CLOSED.id())) closedCount++;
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
        return closedCount;
    }

    // ---------------------------------------------------------------------
    // Skill helpers
    // ---------------------------------------------------------------------

    /** Set every skill (max + current) to {@code level}; Hits floors at 10. */
    private void applyAllStats(Player player, int level) {
        int skillCount = player.getWorld().getServer().getConstants().getSkills().getSkillsCount();
        int hitsId = Skill.HITS.id();
        for (int skillId = 0; skillId < skillCount; skillId++) {
            int target = skillId == hitsId ? Math.max(level, 10) : level;
            player.getSkills().setLevelTo(skillId, target);
            player.getSkills().setLevel(skillId, target);
        }
    }

    /** Per-skill max+current overrides keyed by skill name or numeric id. */
    private void applySkillLevels(Player player, JSONObject skills) {
        for (String key : skills.keySet()) {
            int skillId = resolveSkill(player, key);
            if (skillId < 0) continue;
            int level = skills.getInt(key);
            player.getSkills().setLevelTo(skillId, level);
            player.getSkills().setLevel(skillId, level);
        }
    }

    /** Per-skill experience overrides keyed by skill name or numeric id. */
    private void applySkillXp(Player player, JSONObject xp) {
        for (String key : xp.keySet()) {
            int skillId = resolveSkill(player, key);
            if (skillId < 0) continue;
            player.getSkills().setExperience(skillId, xp.getInt(key));
        }
    }

    /** Per-skill current-level overrides (does not touch max). */
    private void applyCurrentLevels(Player player, JSONObject cur) {
        for (String key : cur.keySet()) {
            int skillId = resolveSkill(player, key);
            if (skillId < 0) continue;
            player.getSkills().setLevel(skillId, cur.getInt(key));
        }
    }

    private int resolveSkill(Player player, String key) {
        try {
            return Integer.parseInt(key);
        } catch (NumberFormatException ex) {
            return player.getWorld().getServer().getConstants().getSkills().getSkillIndex(key.toLowerCase());
        }
    }

    // ---------------------------------------------------------------------
    // Item helpers
    // ---------------------------------------------------------------------

    /**
     * Add inventory items. Each element is {@code [id]} or {@code [id, amount]}.
     * Stackable items take a single Item with amount; non-stackable items are
     * added one slot at a time (Inventory.add with amount>1 on a non-stackable
     * makes a fake stack the client refuses to render). Returns items requested.
     */
    private int addInventoryItems(Player player, JSONArray items) {
        int count = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONArray e = items.getJSONArray(i);
            int id = e.getInt(0);
            int amount = e.length() > 1 ? e.getInt(1) : 1;
            if (id < 0 || amount <= 0) continue;
            boolean stackable = player.getWorld().getServer()
                    .getEntityHandler().getItemDef(id).isStackable();
            if (stackable) {
                player.getCarriedItems().getInventory().add(new Item(id, amount));
            } else {
                int slotsLeft = Inventory.MAX_SIZE - player.getCarriedItems().getInventory().size();
                int n = Math.min(amount, slotsLeft);
                for (int j = 0; j < n; j++) {
                    player.getCarriedItems().getInventory().add(new Item(id, 1));
                }
            }
            count++;
        }
        return count;
    }

    /** Add bank items. Each element is {@code [id]} or {@code [id, amount]}. */
    private int addBankItems(Player player, JSONArray items) {
        int count = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONArray e = items.getJSONArray(i);
            int id = e.getInt(0);
            int amount = e.length() > 1 ? e.getInt(1) : 1;
            if (id < 0 || amount <= 0) continue;
            player.getBank().add(new Item(id, amount));
            count++;
        }
        return count;
    }

    // ---------------------------------------------------------------------
    // Quest + cache helpers
    // ---------------------------------------------------------------------

    /** questId -> stage. Keys are JSON strings; values are stage numbers. */
    private int applyQuestStages(Player player, JSONObject quests) {
        int count = 0;
        for (String key : quests.keySet()) {
            int questId;
            try {
                questId = Integer.parseInt(key);
            } catch (NumberFormatException ex) {
                continue;
            }
            player.updateQuestStage(questId, quests.getInt(key));
            count++;
        }
        return count;
    }

    /**
     * Mark quests complete. Distinct from setting a stage: sendQuestComplete
     * flips the completed state and awards quest points.
     */
    private int applyQuestComplete(Player player, JSONArray done) {
        int count = 0;
        for (int i = 0; i < done.length(); i++) {
            player.sendQuestComplete(done.getInt(i));
            count++;
        }
        return count;
    }

    /** Store typed cache values (boolean / int / string). */
    private int applyCache(Player player, JSONObject cache) {
        int count = 0;
        for (String key : cache.keySet()) {
            Object v = cache.get(key);
            if (v instanceof Boolean) {
                player.getCache().store(key, (Boolean) v);
            } else if (v instanceof Number) {
                // Cache.getInt() requires the value be stored as an Integer (a Long fails its
                // instanceof check and throws) — and the game stores int cache keys via Cache.set(int)
                // (e.g. the "tutorial" gate the tutorial doors read with getInt). So store integral
                // values that fit in an int as Integer via set(); only genuinely-large values fall
                // back to the long overload (getLong consumers).
                long l = ((Number) v).longValue();
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                    player.getCache().set(key, (int) l);
                } else {
                    player.getCache().store(key, l);
                }
            } else {
                player.getCache().store(key, String.valueOf(v));
            }
            count++;
        }
        return count;
    }

    // ---------------------------------------------------------------------
    // Geometry helpers (mirror Admins.spawnNpc / Development.createObject etc.)
    // ---------------------------------------------------------------------

    /** {@code [id, radius?, time?]} per entry; spawns at the player's tile. */
    private int applySpawnNpc(Player player, JSONArray spawns) {
        World world = player.getWorld();
        int count = 0;
        for (int i = 0; i < spawns.length(); i++) {
            JSONArray e = spawns.getJSONArray(i);
            int id = e.getInt(0);
            int radius = e.length() > 1 ? e.getInt(1) : 1;
            int time = e.length() > 2 ? e.getInt(2) : 10;
            if (world.getServer().getEntityHandler().getNpcDef(id) == null) continue;
            int px = player.getX(), py = player.getY();
            final Npc n = new Npc(world, id, px, py, px - radius, px + radius, py - radius, py + radius);
            n.setShouldRespawn(false);
            world.registerNpc(n);
            world.getServer().getGameEventHandler().add(
                new SingleEvent(world, null, time * 60000, "Test Spawn NPC") {
                    @Override
                    public void action() {
                        n.remove();
                    }
                });
            count++;
        }
        return count;
    }

    /** Server NPC instance indices to unregister. */
    private int applyRemoveNpc(Player player, JSONArray indices) {
        World world = player.getWorld();
        int count = 0;
        for (int i = 0; i < indices.length(); i++) {
            Npc npc = world.getNpc(indices.getInt(i));
            if (npc == null) continue;
            world.unregisterNpc(npc);
            count++;
        }
        return count;
    }

    /** {@code [id, x?, z?]} per entry (x,z default to the player's tile). */
    private int applyAddScenery(Player player, JSONArray scenery) {
        World world = player.getWorld();
        int count = 0;
        for (int i = 0; i < scenery.length(); i++) {
            JSONArray e = scenery.getJSONArray(i);
            int id = e.getInt(0);
            int x = e.length() > 1 ? e.getInt(1) : player.getX();
            int y = e.length() > 2 ? e.getInt(2) : player.getY();
            if (!world.withinWorld(x, y)) continue;
            if (world.getServer().getEntityHandler().getGameObjectDef(id) == null) continue;
            world.registerGameObject(new GameObject(world, Point.location(x, y), id, 0, 0));
            count++;
        }
        return count;
    }

    /** {@code [x, z]} per entry; unregisters the scenery at that tile. */
    private int applyRemoveScenery(Player player, JSONArray scenery) {
        World world = player.getWorld();
        int count = 0;
        for (int i = 0; i < scenery.length(); i++) {
            JSONArray e = scenery.getJSONArray(i);
            int x = e.getInt(0), y = e.getInt(1);
            Point loc = Point.location(x, y);
            GameObject obj = world.getRegionManager().getRegion(loc).getGameObject(loc);
            if (obj == null) continue;
            world.unregisterGameObject(obj);
            count++;
        }
        return count;
    }

    // ---------------------------------------------------------------------
    // Web restoration (unchanged)
    // ---------------------------------------------------------------------

    /** Boundary id of a slashable web (see CutWeb). */
    private static final int WEB_BOUNDARY_ID = 24;

    /**
     * Re-register every web boundary that isn't currently present in its region
     * — i.e. webs a test slashed and that CutWeb removed/replaced pending a
     * timed respawn. Webs already intact are left untouched. Returns the number
     * of webs restored.
     */
    private int restoreWebs(World world) {
        int restored = 0;
        List<GameObjectLoc> allLocs =
                world.getWorldLoader().getWorldPopulator().getGameObjectLocs();
        for (GameObjectLoc loc : allLocs) {
            if (loc.getId() != WEB_BOUNDARY_ID || loc.getType() != 1) continue;
            Point at = Point.location(loc.getX(), loc.getY());
            Region region = world.getRegionManager().getRegion(at);
            GameObject existing = region.getWallGameObject(at, loc.getDirection());
            if (existing != null && existing.getID() == WEB_BOUNDARY_ID) continue;
            world.registerGameObject(new GameObject(world, loc));
            restored++;
        }
        return restored;
    }

    // ---------------------------------------------------------------------
    // Cache-flag reset (unchanged)
    // ---------------------------------------------------------------------

    /**
     * Account-scoped cache keys that survive {@code ::testreset}. Everything
     * else in the player cache is quest progress or gameplay volatiles a test
     * fixture wants back at defaults. The keep-list covers the keys the server
     * core reads for login/session/account behaviour.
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

    // ---------------------------------------------------------------------
    // Door/gate closers (unchanged)
    // ---------------------------------------------------------------------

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
     */
    private int closeFaladorCastleDoors(World world) {
        int closed = 0;
        ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, Region>> regions =
                world.getRegionManager().getRegions();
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
