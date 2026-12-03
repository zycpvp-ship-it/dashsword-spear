package dash.mod;

import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class DashMod implements ModInitializer {

    /** Dash distance in blocks. */
    public static final double DASH_DISTANCE = 15.0;
    /** How many dashes you can store. */
    public static final int MAX_CHARGES = 2;
    /** Ticks to get one charge back (20 ticks = 1 second). 200 = 10 seconds. */
    public static final int RECHARGE_TICKS = 200;
    /** Minimum ticks between two dashes (stops accidental double use). */
    public static final int MIN_GAP_TICKS = 6;
    /** Upward launch after the dash (higher = higher). */
    public static final double UP_BOOST = 0.9;
    /** Forward speed kept after the dash. */
    public static final double FORWARD_BOOST = 1.0;

    private static class State {
        int charges = MAX_CHARGES;
        long nextRecharge = 0;
        long lastUse = -100;
    }

    private final Map<UUID, State> states = new HashMap<>();
    private long ticks = 0;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> register(dispatcher));

        // Shift + right click in the air
        UseItemCallback.EVENT.register((player, world, hand) -> handleUse(player, world, hand));

        // Shift + right click on a block (so it works "anywhere")
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> handleUse(player, world, hand));

        // Recharge charges and show the counter
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            ticks++;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                tickPlayer(p);
            }
        });
    }

    // ---------------------------------------------------------------- command

    private void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("dash")
                .then(Commands.literal("sword").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    give(p, makeSword((ServerLevel) p.level()));
                    return 1;
                }))
                .then(Commands.literal("spear").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayerOrException();
                    give(p, makeSpear((ServerLevel) p.level()));
                    return 1;
                })));
    }

    private void give(ServerPlayer p, ItemStack stack) {
        if (!p.getInventory().add(stack)) {
            p.drop(stack, false);
        }
    }

    // ------------------------------------------------------------------ items

    private ItemStack makeSword(ServerLevel level) {
        ItemStack s = new ItemStack(Items.NETHERITE_SWORD);
        mark(s, "Dash Sword", ChatFormatting.LIGHT_PURPLE);
        ench(level, s, Enchantments.SHARPNESS, 5);
        ench(level, s, Enchantments.FIRE_ASPECT, 2);
        ench(level, s, Enchantments.LOOTING, 3);
        ench(level, s, Enchantments.KNOCKBACK, 2);
        ench(level, s, Enchantments.SWEEPING_EDGE, 3);
        ench(level, s, Enchantments.UNBREAKING, 3);
        ench(level, s, Enchantments.MENDING, 1);
        return s;
    }

    private ItemStack makeSpear(ServerLevel level) {
        ItemStack s = new ItemStack(Items.NETHERITE_SPEAR);
        mark(s, "Dash Spear", ChatFormatting.AQUA);
        ench(level, s, Enchantments.LUNGE, 3);
        ench(level, s, Enchantments.SHARPNESS, 5);
        ench(level, s, Enchantments.FIRE_ASPECT, 2);
        ench(level, s, Enchantments.LOOTING, 3);
        ench(level, s, Enchantments.KNOCKBACK, 2);
        ench(level, s, Enchantments.UNBREAKING, 3);
        ench(level, s, Enchantments.MENDING, 1);
        return s;
    }

    private void mark(ItemStack stack, String name, ChatFormatting color) {
        stack.set(DataComponents.CUSTOM_NAME,
                Component.literal(name).withStyle(color, ChatFormatting.BOLD));
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.putBoolean("dash", true));
    }

    private void ench(ServerLevel level, ItemStack stack, ResourceKey<Enchantment> key, int lvl) {
        level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                .get(key)
                .ifPresent((Holder<Enchantment> h) -> stack.enchant(h, lvl));
    }

    private boolean isDashItem(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().contains("dash");
    }

    // ---------------------------------------------------------------- charges

    private State stateOf(ServerPlayer p) {
        return states.computeIfAbsent(p.getUUID(), id -> new State());
    }

    private void tickPlayer(ServerPlayer p) {
        State s = stateOf(p);

        if (s.charges < MAX_CHARGES && ticks >= s.nextRecharge) {
            s.charges++;
            if (s.charges < MAX_CHARGES) {
                s.nextRecharge = ticks + RECHARGE_TICKS;
            }
        }

        if (ticks % 5 == 0 && (isDashItem(p.getMainHandItem()) || isDashItem(p.getOffhandItem()))) {
            show(p, s);
        }
    }

    private void show(ServerPlayer p, State s) {
        String text = "Dash " + s.charges + "/" + MAX_CHARGES;
        if (s.charges < MAX_CHARGES) {
            long left = Math.max(0, s.nextRecharge - ticks);
            text += "  (" + ((left + 19) / 20) + "s)";
        }
        ChatFormatting color = s.charges > 0 ? ChatFormatting.GREEN : ChatFormatting.RED;
        p.displayClientMessage(Component.literal(text).withStyle(color, ChatFormatting.BOLD), true);
    }

    // ------------------------------------------------------------------- dash

    private InteractionResult handleUse(Player player, Level world, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND || !player.isShiftKeyDown()) return InteractionResult.PASS;
        ItemStack stack = player.getItemInHand(hand);
        if (!isDashItem(stack)) return InteractionResult.PASS;

        // Client: just swallow the click so the spear doesn't start its normal charge
        if (world.isClientSide()) return InteractionResult.SUCCESS;

        if (!(player instanceof ServerPlayer sp)) return InteractionResult.SUCCESS;

        State s = stateOf(sp);
        if (s.charges <= 0) {
            show(sp, s);
            return InteractionResult.SUCCESS;
        }
        if (ticks - s.lastUse < MIN_GAP_TICKS) return InteractionResult.SUCCESS;

        s.lastUse = ticks;
        if (s.charges == MAX_CHARGES) {
            s.nextRecharge = ticks + RECHARGE_TICKS;
        }
        s.charges--;

        dash(sp);
        show(sp, s);
        return InteractionResult.SUCCESS;
    }

    private void dash(ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        Vec3 dir = player.getLookAngle().normalize();
        Vec3 start = player.position();

        // Walk along the look direction in small steps and stop before hitting a wall
        double travelled = 0;
        final double step = 0.5;
        while (travelled + step <= DASH_DISTANCE) {
            Vec3 offset = dir.scale(travelled + step);
            AABB moved = player.getBoundingBox().move(offset);
            if (!level.noCollision(player, moved)) break;
            travelled += step;
        }

        Vec3 target = start.add(dir.scale(travelled));

        // Sound + particles at the start
        level.playSound(null, start.x, start.y, start.z,
                SoundEvents.ENDERMAN_TELEPORT, SoundSource.PLAYERS, 1.0f, 1.4f);
        level.sendParticles(ParticleTypes.CLOUD, start.x, start.y + 1, start.z, 20, 0.3, 0.5, 0.3, 0.05);

        if (travelled >= 0.5) {
            player.connection.teleport(target.x, target.y, target.z, player.getYRot(), player.getXRot());
        }
        player.fallDistance = 0;

        // Launch upward (and keep some forward speed)
        player.setDeltaMovement(dir.x * FORWARD_BOOST, UP_BOOST, dir.z * FORWARD_BOOST);
        player.connection.send(new ClientboundSetEntityMotionPacket(player));

        // Sound + particles at the end
        level.playSound(null, target.x, target.y, target.z,
                SoundEvents.FIREWORK_ROCKET_LAUNCH, SoundSource.PLAYERS, 1.0f, 1.0f);
        level.sendParticles(ParticleTypes.CLOUD, target.x, target.y + 1, target.z, 20, 0.3, 0.5, 0.3, 0.05);
    }
}
