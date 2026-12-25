package modtools;

import com.google.gson.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.*;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public class ModTools implements ModInitializer {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("modtools.json");
    private final Map<UUID, Vec3> frozenAt = new HashMap<>();
    private JsonObject data = new JsonObject();
    private MinecraftServer server;
    private int ticks;

    @Override
    public void onInitialize() {
        load();
        ServerLifecycleEvents.SERVER_STARTED.register(s -> server = s);
        CommandRegistrationCallback.EVENT.register((d, access, env) -> {
            for (String name : List.of("freeze", "god", "lockjoin", "nopvp", "nobreak", "deathkick", "kit", "cteam", "npc", "citem")) {
                d.register(Commands.literal(name)
                        .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                        .executes(c -> handle(c.getSource(), name, ""))
                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                .executes(c -> handle(c.getSource(), name, StringArgumentType.getString(c, "args")))));
            }
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, s) -> {
            if (flag("lockjoin") && !isOp(handler.player))
                handler.disconnect(Component.literal("Joining is currently disabled."));
        });
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, be) ->
                !frozen(player.getUUID()) && (!flag("nobreak") || (player instanceof ServerPlayer p && isOp(p))));
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (source.getEntity() instanceof ServerPlayer a && frozen(a.getUUID())) return false;
            if (!(entity instanceof ServerPlayer p)) return true;
            if (inList("god", p.getUUID()) && !source.is(DamageTypes.GENERIC_KILL)) return false;
            return !(flag("nopvp") && source.getEntity() instanceof ServerPlayer a && a != p);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer p && flag("deathkick") && !isOp(p)) {
                String text = data.has("deathmessage") ? data.get("deathmessage").getAsString() : "You died!";
                server.execute(() -> p.connection.disconnect(Component.literal(color(text))));
            }
        });

        UseBlockCallback.EVENT.register((player, level, hand, hit) ->
                frozen(player.getUUID()) ? InteractionResult.FAIL : InteractionResult.PASS);
        UseItemCallback.EVENT.register((player, level, hand) ->
                frozen(player.getUUID()) ? InteractionResult.FAIL : InteractionResult.PASS);
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) ->
                frozen(player.getUUID()) ? InteractionResult.FAIL : InteractionResult.PASS);
        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (frozen(player.getUUID())) return InteractionResult.FAIL;
            if (!(player instanceof ServerPlayer p) || hand != InteractionHand.MAIN_HAND
                    || entity.getType() != EntityType.MANNEQUIN || entity.getCustomName() == null)
                return InteractionResult.PASS;
            JsonArray actions = section("actions").getAsJsonArray(entity.getCustomName().getString());
            if (actions == null) return InteractionResult.PASS;
            for (JsonElement e : actions) {
                String[] part = e.getAsString().split(" ", 2);
                String who = p.getScoreboardName();
                String text = part[1].replace("%player%", who);
                if (part[0].equals("msg")) p.sendSystemMessage(Component.literal(color(text)));
                else if (part[0].equals("player")) run(p.createCommandSourceStack(), text);
                else run(server.createCommandSourceStack(), text);
            }
            return InteractionResult.SUCCESS;
        });

        ServerTickEvents.END_SERVER_TICK.register(s -> {
            for (ServerPlayer p : s.getPlayerList().getPlayers()) {
                if (!frozen(p.getUUID())) { frozenAt.remove(p.getUUID()); continue; }
                Vec3 at = frozenAt.computeIfAbsent(p.getUUID(), k -> p.position());
                if (p.position().distanceToSqr(at) > 0.01)
                    p.connection.teleport(at.x, at.y, at.z, p.getYRot(), p.getXRot());
            }
            if (++ticks % 4 == 0)
                run(s.createCommandSourceStack().withSuppressedOutput(),
                        "execute as @e[type=minecraft:mannequin,tag=mt_look] at @s run rotate @s facing entity @p eyes");
        });
    }

    private int handle(CommandSourceStack s, String cmd, String raw) {
        String[] a = raw.isBlank() ? new String[0] : raw.trim().split(" ");
        try {
            switch (cmd) {
                case "freeze" -> toggleList(s, "frozen", player(s, a[0]));
                case "god" -> toggleList(s, "god", a.length > 0 ? player(s, a[0]) : s.getPlayerOrException());
                case "lockjoin", "nopvp", "nobreak" -> toggle(s, cmd);
                case "deathkick" -> {
                    if (a.length > 1 && a[0].equals("message")) { data.addProperty("deathmessage", rest(a, 1)); save(); }
                    else toggle(s, cmd);
                }
                case "kit" -> stored(s, "kits", a);
                case "cteam" -> team(s, a);
                case "npc" -> npc(s, a);
                case "citem" -> item(s, a);
            }
        } catch (ArrayIndexOutOfBoundsException e) {
            say(s, "Missing arguments.");
        } catch (Exception e) {
            say(s, "Error: " + e.getMessage());
        }
        return 1;
    }

    private void team(CommandSourceStack s, String[] a) {
        switch (a[0]) {
            case "create" -> {
                run(s, "team add " + a[1]);
                if (a.length > 2) run(s, "team modify " + a[1] + " color " + a[2]);
                run(s, "team modify " + a[1] + " friendlyFire false");
            }
            case "delete" -> run(s, "team remove " + a[1]);
            case "join" -> run(s, "team join " + a[1] + " " + a[2]);
            case "leave" -> run(s, "team leave " + a[1]);
            case "ff" -> run(s, "team modify " + a[1] + " friendlyFire " + a[2].equals("on"));
            case "list" -> run(s, "team list");
            default -> say(s, "create, delete, join, leave, ff or list");
        }
    }

    private void npc(CommandSourceStack s, String[] a) {
        String id = a[1];
        if (!id.matches("[A-Za-z0-9_]{1,16}")) { say(s, "NPC ids: letters, numbers and _ only."); return; }
        String sel = "@e[type=minecraft:mannequin,tag=mt_" + id + ",limit=1]";
        switch (a[0]) {
            case "create" -> run(s, "summon minecraft:mannequin ~ ~ ~ {Tags:[\"mt_" + id + "\"],CustomName:\"" + id
                    + "\",profile:" + GSON.toJson(a.length > 2 ? a[2] : id) + ",immovable:1b,Invulnerable:1b,hide_description:1b}");
            case "remove" -> run(s, "kill " + sel);
            case "skin" -> run(s, "data merge entity " + sel + " {profile:" + GSON.toJson(a[2]) + "}");
            case "pose" -> run(s, "data merge entity " + sel + " {pose:" + GSON.toJson(a[2]) + "}");
            case "tp" -> run(s, "tp " + sel + " @s");
            case "look" -> run(s, "tag " + sel + (a[2].equals("on") ? " add" : " remove") + " mt_look");
            case "hold" -> run(s, "item replace entity " + sel + " weapon.mainhand from entity @s weapon.mainhand");
            case "armor" -> {
                for (String slot : List.of("head", "chest", "legs", "feet"))
                    run(s, "item replace entity " + sel + " armor." + slot + " from entity @s armor." + slot);
            }
            case "action" -> {
                JsonObject all = section("actions");
                if (a[2].equals("clear")) all.remove(id);
                else if (List.of("msg", "player", "console").contains(a[2]) && a.length > 3) {
                    if (!all.has(id)) all.add(id, new JsonArray());
                    all.getAsJsonArray(id).add(a[2] + " " + rest(a, 3));
                } else { say(s, "action <msg|player|console|clear> <text>"); return; }
                save();
                say(s, "Actions updated.");
            }
            default -> say(s, "Unknown NPC option.");
        }
    }

    private void item(CommandSourceStack s, String[] a) throws Exception {
        String mod = "item modify entity @s weapon.mainhand ";
        switch (a[0]) {
            case "new" -> run(s, "give @s " + a[1]);
            case "name" -> run(s, mod + "{function:\"minecraft:set_name\",target:\"custom_name\",name:" + GSON.toJson(color(rest(a, 1))) + "}");
            case "lore" -> run(s, mod + "{function:\"minecraft:set_lore\",mode:\"append\",lore:[" + GSON.toJson(color(rest(a, 1))) + "]}");
            case "enchant" -> run(s, mod + "{function:\"minecraft:set_enchantments\",enchantments:{\"minecraft:" + a[1] + "\":" + Integer.parseInt(a[2]) + "}}");
            case "trim" -> components(s, "\"minecraft:trim\":{pattern:\"minecraft:" + a[1] + "\",material:\"minecraft:" + a[2] + "\"}");
            case "unbreakable" -> components(s, "\"minecraft:unbreakable\":{}");
            case "glow" -> components(s, "\"minecraft:enchantment_glint_override\":true");
            case "damage", "speed" -> {
                boolean dmg = a[0].equals("damage");
                double amount = Double.parseDouble(a[1]) - (dmg ? 1 : 4);
                run(s, mod + "{function:\"minecraft:set_attributes\",replace:false,modifiers:[{id:\"modtools:" + a[0]
                        + "\",attribute:\"minecraft:attack_" + a[0] + "\",amount:" + amount + ",operation:\"add_value\",slot:\"mainhand\"}]}");
            }
            default -> stored(s, "items", a);
        }
    }
    private void components(CommandSourceStack s, String body) {
        run(s, "item modify entity @s weapon.mainhand {function:\"minecraft:set_components\",components:{" + body + "}}");
    }

    /** save, give, delete and list for kits (whole inventory) and items (held item). */
    private void stored(CommandSourceStack s, String type, String[] a) throws Exception {
        JsonObject all = section(type);
        if (a[0].equals("list")) { say(s, type + ": " + all.keySet()); return; }
        String id = a[1];
        var ops = s.getServer().registryAccess().createSerializationContext(JsonOps.INSTANCE);
        switch (a[0]) {
            case "save" -> {
                ServerPlayer p = s.getPlayerOrException();
                JsonObject slots = new JsonObject();
                if (type.equals("items")) {
                    ItemStack held = p.getMainHandItem();
                    if (held.isEmpty()) { say(s, "Hold an item first."); return; }
                    slots.add("0", ItemStack.CODEC.encodeStart(ops, held).getOrThrow());
                } else {
                    var inv = p.getInventory();
                    for (int i = 0; i < inv.getContainerSize(); i++)
                        if (!inv.getItem(i).isEmpty())
                            slots.add(String.valueOf(i), ItemStack.CODEC.encodeStart(ops, inv.getItem(i)).getOrThrow());
                }
                all.add(id, slots);
                save();
                say(s, "Saved " + id);
            }
            case "delete" -> { all.remove(id); save(); say(s, "Deleted " + id); }
            case "give" -> {
                JsonObject slots = all.getAsJsonObject(id);
                if (slots == null) { say(s, "Not found: " + id); return; }
                ServerPlayer p = a.length > 2 ? player(s, a[2]) : s.getPlayerOrException();
                if (type.equals("kits")) p.getInventory().clearContent();
                for (var e : slots.entrySet()) {
                    ItemStack stack = ItemStack.CODEC.parse(ops, e.getValue()).getOrThrow();
                    if (type.equals("kits")) p.getInventory().setItem(Integer.parseInt(e.getKey()), stack);
                    else p.getInventory().add(stack);
                }
                say(s, "Given to " + p.getScoreboardName());
            }
            default -> say(s, "Unknown option.");
        }
    }

    // ---------- helpers ----------
    private static void run(CommandSourceStack s, String command) { s.getServer().getCommands().performPrefixedCommand(s, command); }
    private static void say(CommandSourceStack s, String m) { s.sendSystemMessage(Component.literal("[ModTools] " + m)); }
    private static String color(String t) { return t.replaceAll("&([0-9a-fk-or])", "\u00a7$1"); }
    private static String rest(String[] a, int from) { return String.join(" ", Arrays.copyOfRange(a, from, a.length)); }
    private static boolean isOp(ServerPlayer p) { return Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(p.createCommandSourceStack()); }
    private static ServerPlayer player(CommandSourceStack s, String name) {
        ServerPlayer p = s.getServer().getPlayerList().getPlayerByName(name);
        if (p == null) throw new IllegalArgumentException("Player not online: " + name);
        return p;
    }
    private boolean flag(String key) { return data.has(key) && data.get(key).getAsBoolean(); }
    private void toggle(CommandSourceStack s, String key) {
        data.addProperty(key, !flag(key));
        save();
        say(s, key + ": " + (flag(key) ? "ON" : "OFF"));
    }
    private JsonObject section(String key) {
        if (!data.has(key)) data.add(key, new JsonObject());
        return data.getAsJsonObject(key);
    }
    private boolean inList(String key, UUID id) { return section(key).has(id.toString()); }
    private boolean frozen(UUID id) { return inList("frozen", id); }
    private void toggleList(CommandSourceStack s, String key, ServerPlayer p) {
        JsonObject set = section(key);
        String id = p.getUUID().toString();
        boolean added = set.remove(id) == null;
        if (added) set.addProperty(id, true);
        save();
        say(s, p.getScoreboardName() + " " + key + ": " + (added ? "ON" : "OFF"));
    }
    private void load() {
        try { if (Files.exists(file)) data = JsonParser.parseString(Files.readString(file)).getAsJsonObject(); }
        catch (IOException e) { throw new RuntimeException(e); }
    }
    private void save() {
        try { Files.writeString(file, GSON.toJson(data)); }
        catch (IOException e) { throw new RuntimeException(e); }
    }
}
