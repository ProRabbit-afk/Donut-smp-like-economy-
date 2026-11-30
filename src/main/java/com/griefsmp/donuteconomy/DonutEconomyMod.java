package com.griefsmp.donuteconomy;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.util.*;
import java.util.function.BiConsumer;

public class DonutEconomyMod implements DedicatedServerModInitializer {
    public static final String MOD_ID = "sumiteconomy";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DecimalFormat MONEY_FMT = new DecimalFormat("#,##0.00");

    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
    private static final Path CONFIG_PATH = CONFIG_DIR.resolve("config.json");
    private static final Path SHOP_PATH = CONFIG_DIR.resolve("shop.json");
    private static final Path SELL_PATH = CONFIG_DIR.resolve("sell.json");
    private static final Path DATA_PATH = CONFIG_DIR.resolve("data.json");

    public static MainConfig config = new MainConfig();
    public static ShopConfig shopConfig = ShopConfig.createDefault();
    public static SellConfig sellConfig = SellConfig.createDefault();
    public static ServerData serverData = new ServerData();

    @Override
    public void onInitializeServer() {
        loadAllConfigs();
        loadData();

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer player = handler.getPlayer();
            PlayerAccount acc = serverData.accounts.computeIfAbsent(
                    player.getUUID(),
                    id -> new PlayerAccount(player.getGameProfile().getName(), config.startingBalance)
            );
            acc.name = player.getGameProfile().getName();
            saveData();
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> saveData());

        // PvP Kill Money Steal + Bounty Claim
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (entity instanceof ServerPlayer victim && damageSource.getEntity() instanceof ServerPlayer killer) {
                if (victim.getUUID().equals(killer.getUUID())) return;

                String sym = config.currencySymbol;
                PlayerAccount victimAcc = getOrCreateAccount(victim);
                PlayerAccount killerAcc = getOrCreateAccount(killer);

                // 1. Percentage Steal
                if (config.pvpStealPercentage > 0 && victimAcc.balance > 0) {
                    double stolen = Math.floor((victimAcc.balance * (config.pvpStealPercentage / 100.0)) * 100.0) / 100.0;
                    if (stolen >= config.minPvpStealAmount) {
                        victimAcc.balance -= stolen;
                        killerAcc.balance += stolen;
                        victim.sendSystemMessage(Component.literal("§c§lPVP §8» §7You lost §c" + sym + fmt(stolen) + " §7to §f" + killer.getGameProfile().getName() + "§7!"));
                        killer.sendSystemMessage(Component.literal("§a§lPVP §8» §7You stole §a" + sym + fmt(stolen) + " §7from §f" + victim.getGameProfile().getName() + "§7!"));
                    }
                }

                // 2. Claim Active Bounty
                Double bounty = serverData.bounties.remove(victim.getUUID());
                if (bounty != null && bounty > 0) {
                    killerAcc.balance += bounty;
                    killer.getServer().getPlayerList().broadcastSystemMessage(
                            Component.literal("§6§lBOUNTY §8» §f" + killer.getGameProfile().getName() + " §7claimed a §a" + sym + fmt(bounty) + " §7bounty on §f" + victim.getGameProfile().getName() + "§7!"),
                            false
                    );
                }

                saveData();
            }
        });

        registerCommands();
        LOGGER.info("SumitECONOMY (DonutSMP Edition) loaded for Minecraft 26.3!");
    }

    // ==================== COMMAND REGISTRATION ====================

    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            // /bal & /balance
            for (String cmd : List.of("bal", "balance")) {
                dispatcher.register(Commands.literal(cmd)
                        .executes(ctx -> {
                            openBalanceGui(ctx.getSource().getPlayerOrException());
                            return 1;
                        })
                        .then(Commands.argument("player", EntityArgument.player())
                                .executes(ctx -> {
                                    ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                    double bal = getOrCreateAccount(target).balance;
                                    ctx.getSource().sendSuccess(() -> Component.literal("§a§lBAL §8» §f" + target.getGameProfile().getName() + " §7has §a" + config.currencySymbol + fmt(bal)), false);
                                    return 1;
                                })));
            }

            // /baltop
            dispatcher.register(Commands.literal("baltop")
                    .executes(ctx -> {
                        openBaltopGui(ctx.getSource().getPlayerOrException(), 0);
                        return 1;
                    }));

            // /pay <player> <amount>
            dispatcher.register(Commands.literal("pay")
                    .then(Commands.argument("player", EntityArgument.player())
                            .then(Commands.argument("amount", DoubleArgumentType.doubleArg(0.01))
                                    .executes(ctx -> {
                                        ServerPlayer sender = ctx.getSource().getPlayerOrException();
                                        ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                        double amount = Math.floor(DoubleArgumentType.getDouble(ctx, "amount") * 100.0) / 100.0;

                                        if (sender.getUUID().equals(target.getUUID())) {
                                            sender.sendSystemMessage(Component.literal("§c§lPAY §8» §7You cannot pay yourself."));
                                            return 0;
                                        }

                                        PlayerAccount senderAcc = getOrCreateAccount(sender);
                                        if (senderAcc.balance < amount) {
                                            sender.sendSystemMessage(Component.literal("§c§lPAY §8» §7Insufficient balance!"));
                                            return 0;
                                        }

                                        PlayerAccount targetAcc = getOrCreateAccount(target);
                                        senderAcc.balance -= amount;
                                        targetAcc.balance += amount;
                                        saveData();

                                        String sym = config.currencySymbol;
                                        sender.sendSystemMessage(Component.literal("§a§lPAY §8» §7Sent §a" + sym + fmt(amount) + " §7to §f" + target.getGameProfile().getName()));
                                        target.sendSystemMessage(Component.literal("§a§lPAY §8» §7Received §a" + sym + fmt(amount) + " §7from §f" + sender.getGameProfile().getName()));
                                        return 1;
                                    }))));

            // /shop
            dispatcher.register(Commands.literal("shop")
                    .executes(ctx -> {
                        openShopCategoriesGui(ctx.getSource().getPlayerOrException());
                        return 1;
                    }));

            // /sell
            dispatcher.register(Commands.literal("sell")
                    .executes(ctx -> {
                        if (!sellConfig.allowSelling) {
                            ctx.getSource().sendFailure(Component.literal("§c§lSELL §8» §7Selling is currently disabled on this server."));
                            return 0;
                        }
                        openSellGui(ctx.getSource().getPlayerOrException());
                        return 1;
                    }));

            // /ah & /ah sell <price>
            dispatcher.register(Commands.literal("ah")
                    .executes(ctx -> {
                        openAuctionGui(ctx.getSource().getPlayerOrException(), 0);
                        return 1;
                    })
                    .then(Commands.literal("sell")
                            .then(Commands.argument("price", DoubleArgumentType.doubleArg(1.0))
                                    .executes(ctx -> {
                                        ServerPlayer player = ctx.getSource().getPlayerOrException();
                                        double price = Math.floor(DoubleArgumentType.getDouble(ctx, "price") * 100.0) / 100.0;
                                        listHeldItemOnAuction(player, price);
                                        return 1;
                                    }))));

            // /bounty & /bounty set <player> <amount>
            dispatcher.register(Commands.literal("bounty")
                    .executes(ctx -> {
                        openBountyGui(ctx.getSource().getPlayerOrException(), 0);
                        return 1;
                    })
                    .then(Commands.literal("set")
                            .then(Commands.argument("player", EntityArgument.player())
                                    .then(Commands.argument("amount", DoubleArgumentType.doubleArg(1.0))
                                            .executes(ctx -> {
                                                ServerPlayer placer = ctx.getSource().getPlayerOrException();
                                                ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                                double amount = Math.floor(DoubleArgumentType.getDouble(ctx, "amount") * 100.0) / 100.0;

                                                if (amount < config.minBountyAmount) {
                                                    placer.sendSystemMessage(Component.literal("§c§lBOUNTY §8» §7Minimum bounty is §c" + config.currencySymbol + fmt(config.minBountyAmount)));
                                                    return 0;
                                                }

                                                PlayerAccount placerAcc = getOrCreateAccount(placer);
                                                if (placerAcc.balance < amount) {
                                                    placer.sendSystemMessage(Component.literal("§c§lBOUNTY §8» §7Insufficient funds!"));
                                                    return 0;
                                                }

                                                placerAcc.balance -= amount;
                                                serverData.bounties.merge(target.getUUID(), amount, Double::sum);
                                                saveData();

                                                String sym = config.currencySymbol;
                                                placer.getServer().getPlayerList().broadcastSystemMessage(
                                                        Component.literal("§6§lBOUNTY §8» §f" + placer.getGameProfile().getName() + " §7placed a §a" + sym + fmt(amount) + " §7bounty on §f" + target.getGameProfile().getName() + "§7!"),
                                                        false
                                                );
                                                return 1;
                                            })))));

            // /eco <give|take|set|reload>
            dispatcher.register(Commands.literal("eco")
                    .requires(src -> src.hasPermission(2))
                    .then(Commands.literal("reload")
                            .executes(ctx -> {
                                loadAllConfigs();
                                ctx.getSource().sendSuccess(() -> Component.literal("§a§lECO §8» §7Reloaded config.json, shop.json, and sell.json!"), true);
                                return 1;
                            }))
                    .then(Commands.literal("give")
                            .then(Commands.argument("player", EntityArgument.player())
                                    .then(Commands.argument("amount", DoubleArgumentType.doubleArg(0.01))
                                            .executes(ctx -> {
                                                ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                                double amount = DoubleArgumentType.getDouble(ctx, "amount");
                                                getOrCreateAccount(target).balance += amount;
                                                saveData();
                                                ctx.getSource().sendSuccess(() -> Component.literal("§a§lECO §8» §7Gave §a" + config.currencySymbol + fmt(amount) + " §7to §f" + target.getGameProfile().getName()), true);
                                                return 1;
                                            }))))
                    .then(Commands.literal("take")
                            .then(Commands.argument("player", EntityArgument.player())
                                    .then(Commands.argument("amount", DoubleArgumentType.doubleArg(0.01))
                                            .executes(ctx -> {
                                                ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                                double amount = DoubleArgumentType.getDouble(ctx, "amount");
                                                PlayerAccount acc = getOrCreateAccount(target);
                                                acc.balance = Math.max(0.0, acc.balance - amount);
                                                saveData();
                                                ctx.getSource().sendSuccess(() -> Component.literal("§a§lECO §8» §7Took §c" + config.currencySymbol + fmt(amount) + " §7from §f" + target.getGameProfile().getName()), true);
                                                return 1;
                                            }))))
                    .then(Commands.literal("set")
                            .then(Commands.argument("player", EntityArgument.player())
                                    .then(Commands.argument("amount", DoubleArgumentType.doubleArg(0.0))
                                            .executes(ctx -> {
                                                ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                                double amount = DoubleArgumentType.getDouble(ctx, "amount");
                                                getOrCreateAccount(target).balance = amount;
                                                saveData();
                                                ctx.getSource().sendSuccess(() -> Component.literal("§a§lECO §8» §7Set §f" + target.getGameProfile().getName() + "§7's balance to §a" + config.currencySymbol + fmt(amount)), true);
                                                return 1;
                                            })))));
        });
    }

    // ==================== 1. BALANCE HUB GUI (/bal) ====================

    private static void openBalanceGui(ServerPlayer player) {
        SimpleContainer inv = new SimpleContainer(27);
        fillBorder(inv, 3);

        PlayerAccount acc = getOrCreateAccount(player);
        String sym = config.currencySymbol;
        int rank = getPlayerRank(player.getUUID());

        inv.setItem(10, createGuiItem(Items.EMERALD, "§a§lYour Balance", List.of(
                "§7Balance: §a" + sym + fmt(acc.balance),
                "§7Server Rank: §e#" + rank,
                "§7PvP Kill Steal: §c" + config.pvpStealPercentage + "%"
        )));
        inv.setItem(12, createGuiItem(Items.NETHER_STAR, "§b§lServer Shop", List.of("§7Browse categories & buy items", "§eClick to open /shop")));
        inv.setItem(13, createGuiItem(Items.GOLD_INGOT, "§e§lSell Items", List.of("§7Drop items to sell for cash", "§eClick to open /sell")));
        inv.setItem(14, createGuiItem(Items.ENDER_CHEST, "§d§lAuction House", List.of("§7Buy & sell items with players", "§eClick to open /ah")));
        inv.setItem(16, createGuiItem(Items.DIAMOND_SWORD, "§c§lBounties & Baltop", List.of("§7Left-Click: §fView /baltop", "§7Right-Click: §fView /bounty")));

        openReadOnlyMenu(player, inv, 3, "§8SumitECONOMY §8| §0Account", (slot, button) -> {
            if (slot == 12) openShopCategoriesGui(player);
            else if (slot == 13 && sellConfig.allowSelling) openSellGui(player);
            else if (slot == 14) openAuctionGui(player, 0);
            else if (slot == 16) {
                if (button == 1) openBountyGui(player, 0);
                else openBaltopGui(player, 0);
            }
        });
    }

    // ==================== 2. BALTOP GUI (/baltop) ====================

    private static void openBaltopGui(ServerPlayer player, int page) {
        SimpleContainer inv = new SimpleContainer(54);
        fillBottomBar(inv, 6);

        List<Map.Entry<UUID, PlayerAccount>> sorted = serverData.accounts.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue().balance, a.getValue().balance))
                .toList();

        int perPage = 45;
        int start = page * perPage;
        String sym = config.currencySymbol;

        for (int i = 0; i < perPage && (start + i) < sorted.size(); i++) {
            Map.Entry<UUID, PlayerAccount> entry = sorted.get(start + i);
            int rank = start + i + 1;
            Item icon = rank == 1 ? Items.NETHER_STAR : (rank == 2 ? Items.DIAMOND : (rank == 3 ? Items.GOLD_INGOT : Items.PAPER));
            inv.setItem(i, createGuiItem(icon, "§6#" + rank + " §f" + entry.getValue().name, List.of(
                    "§7Balance: §a" + sym + fmt(entry.getValue().balance)
            )));
        }

        if (page > 0) inv.setItem(45, createGuiItem(Items.ARROW, "§e« Previous Page", List.of()));
        inv.setItem(49, createGuiItem(Items.BARRIER, "§cBack to Account", List.of()));
        if (start + perPage < sorted.size()) inv.setItem(53, createGuiItem(Items.ARROW, "§eNext Page »", List.of()));

        openReadOnlyMenu(player, inv, 6, "§8Leaderboard §8| §0Page " + (page + 1), (slot, button) -> {
            if (slot == 45 && page > 0) openBaltopGui(player, page - 1);
            else if (slot == 49) openBalanceGui(player);
            else if (slot == 53 && start + perPage < sorted.size()) openBaltopGui(player, page + 1);
        });
    }

    // ==================== 3. CATEGORY SHOP GUI (/shop) ====================

    private static void openShopCategoriesGui(ServerPlayer player) {
        SimpleContainer inv = new SimpleContainer(27);
        fillBorder(inv, 3);

        for (ShopCategory cat : shopConfig.categories) {
            if (cat.slot >= 0 && cat.slot < 27) {
                inv.setItem(cat.slot, createGuiItem(resolveItem(cat.icon), cat.title, List.of(
                        "§7Items available: §f" + cat.items.size(),
                        "§eClick to browse category!"
                )));
            }
        }

        inv.setItem(22, createGuiItem(Items.EMERALD, "§a§lBalance: §f" + config.currencySymbol + fmt(getOrCreateAccount(player).balance), List.of("§7Click to return to /bal")));

        openReadOnlyMenu(player, inv, 3, "§8Server Shop §8| §0Select Category", (slot, button) -> {
            if (slot == 22) {
                openBalanceGui(player);
                return;
            }
            for (ShopCategory cat : shopConfig.categories) {
                if (cat.slot == slot) {
                    openCategoryItemsGui(player, cat, 0);
                    return;
                }
            }
        });
    }

    private static void openCategoryItemsGui(ServerPlayer player, ShopCategory category, int page) {
        SimpleContainer inv = new SimpleContainer(54);
        fillBottomBar(inv, 6);

        int perPage = 45;
        int start = page * perPage;
        String sym = config.currencySymbol;

        for (int i = 0; i < perPage && (start + i) < category.items.size(); i++) {
            ShopItem item = category.items.get(start + i);
            double stackPrice = item.buyPrice * 64;
            inv.setItem(i, createGuiItem(resolveItem(item.item), "§b" + item.name, List.of(
                    "§7Buy 1x: §a" + sym + fmt(item.buyPrice),
                    "§7Buy 64x: §a" + sym + fmt(stackPrice),
                    "",
                    "§eLeft-Click §7to buy §f1x",
                    "§eRight-Click §7to buy §f64x"
            )));
        }

        if (page > 0) inv.setItem(45, createGuiItem(Items.ARROW, "§e« Previous Page", List.of()));
        inv.setItem(49, createGuiItem(Items.BARRIER, "§cBack to Categories", List.of()));
        inv.setItem(50, createGuiItem(Items.EMERALD, "§aYour Balance: §f" + sym + fmt(getOrCreateAccount(player).balance), List.of()));
        if (start + perPage < category.items.size()) inv.setItem(53, createGuiItem(Items.ARROW, "§eNext Page »", List.of()));

        openReadOnlyMenu(player, inv, 6, category.title + " §8(Page " + (page + 1) + ")", (slot, button) -> {
            if (slot == 45 && page > 0) {
                openCategoryItemsGui(player, category, page - 1);
            } else if (slot == 49) {
                openShopCategoriesGui(player);
            } else if (slot == 53 && start + perPage < category.items.size()) {
                openCategoryItemsGui(player, category, page + 1);
            } else if (slot >= 0 && slot < perPage && (start + slot) < category.items.size()) {
                ShopItem chosen = category.items.get(start + slot);
                int qty = (button == 1) ? 64 : 1;
                handleShopPurchase(player, chosen, qty);
                openCategoryItemsGui(player, category, page);
            }
        });
    }

    private static void handleShopPurchase(ServerPlayer player, ShopItem entry, int amount) {
        double totalCost = entry.buyPrice * amount;
        PlayerAccount acc = getOrCreateAccount(player);
        String sym = config.currencySymbol;

        if (acc.balance < totalCost) {
            player.sendSystemMessage(Component.literal("§c§lSHOP §8» §7You need §c" + sym + fmt(totalCost) + " §7to buy this!"));
            return;
        }

        acc.balance -= totalCost;
        saveData();

        ItemStack bought = new ItemStack(resolveItem(entry.item), amount);
        if (!player.getInventory().add(bought)) {
            player.drop(bought, false);
        }

        player.sendSystemMessage(Component.literal("§a§lSHOP §8» §7Bought §f" + amount + "x " + entry.name + " §7for §a" + sym + fmt(totalCost)));
    }

    // ==================== 4. SELL DROP-BOX GUI (/sell) ====================

    private static void openSellGui(ServerPlayer player) {
        SimpleContainer inv = new SimpleContainer(36) {
            @Override
            public void stopOpen(Player p) {
                super.stopOpen(p);
                if (!(p instanceof ServerPlayer sp)) return;

                double totalEarned = 0.0;
                int soldCount = 0;
                int returnedCount = 0;

                for (int i = 0; i < getContainerSize(); i++) {
                    ItemStack stack = getItem(i);
                    if (stack.isEmpty()) continue;

                    String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                    Double unitPrice = sellConfig.prices.get(id);

                    boolean canSell = (unitPrice != null && unitPrice > 0.0);
                    if (!canSell && !sellConfig.sellOnlyListedItems && sellConfig.defaultUnlistedPrice > 0.0) {
                        unitPrice = sellConfig.defaultUnlistedPrice;
                        canSell = true;
                    }

                    if (canSell) {
                        totalEarned += unitPrice * stack.getCount();
                        soldCount += stack.getCount();
                        setItem(i, ItemStack.EMPTY);
                    } else {
                        returnedCount += stack.getCount();
                        ItemStack refund = stack.copy();
                        setItem(i, ItemStack.EMPTY);
                        if (!sp.getInventory().add(refund)) {
                            sp.drop(refund, false);
                        }
                    }
                }

                if (totalEarned > 0) {
                    getOrCreateAccount(sp).balance += totalEarned;
                    saveData();
                    sp.sendSystemMessage(Component.literal("§a§lSELL §8» §7Sold §f" + soldCount + " items §7for §a" + config.currencySymbol + fmt(totalEarned) + "§7!"));
                }
                if (returnedCount > 0) {
                    sp.sendSystemMessage(Component.literal("§e§lSELL §8» §7Returned §f" + returnedCount + " unsellable items §7to your inventory."));
                }
            }
        };

        player.openMenu(new SimpleMenuProvider(
                (syncId, playerInv, p) -> new ChestMenu(MenuType.GENERIC_9x4, syncId, playerInv, inv, 4),
                Component.literal("§8Drop Items & Close to Sell")
        ));
    }

    // ==================== 5. AUCTION HOUSE GUI (/ah) ====================

    private static void listHeldItemOnAuction(ServerPlayer player, double price) {
        ItemStack held = player.getMainHandItem();
        if (held.isEmpty()) {
            player.sendSystemMessage(Component.literal("§c§lAH §8» §7Hold the item you want to auction in your main hand!"));
            return;
        }

        long playerListings = serverData.auctions.stream().filter(a -> a.sellerUuid.equals(player.getUUID())).count();
        if (playerListings >= config.maxAuctionsPerPlayer) {
            player.sendSystemMessage(Component.literal("§c§lAH §8» §7You already have the maximum of §f" + config.maxAuctionsPerPlayer + " §7active listings."));
            return;
        }

        String serializedNbt = serializeStack(held);
        if (serializedNbt == null) {
            player.sendSystemMessage(Component.literal("§c§lAH §8» §7Failed to serialize item for auction."));
            return;
        }

        AuctionListing listing = new AuctionListing(
                UUID.randomUUID(),
                player.getUUID(),
                player.getGameProfile().getName(),
                serializedNbt,
                price,
                System.currentTimeMillis()
        );

        player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        serverData.auctions.add(listing);
        saveData();

        player.sendSystemMessage(Component.literal("§d§lAH §8» §7Listed your item on the Auction House for §a" + config.currencySymbol + fmt(price) + "§7!"));
    }

    private static void openAuctionGui(ServerPlayer player, int page) {
        SimpleContainer inv = new SimpleContainer(54);
        fillBottomBar(inv, 6);

        int perPage = 45;
        int start = page * perPage;
        String sym = config.currencySymbol;

        for (int i = 0; i < perPage && (start + i) < serverData.auctions.size(); i++) {
            AuctionListing listing = serverData.auctions.get(start + i);
            ItemStack display = deserializeStack(listing.itemNbt);
            if (display.isEmpty()) display = new ItemStack(Items.BARRIER);

            boolean isOwner = listing.sellerUuid.equals(player.getUUID());
            List<String> lore = new ArrayList<>();
            lore.add("§7Seller: §f" + listing.sellerName);
            lore.add("§7Price: §a" + sym + fmt(listing.price));
            lore.add("");
            lore.add(isOwner ? "§cClick to CANCEL & reclaim item" : "§eClick to BUY this listing");

            ItemLore existingLore = display.get(DataComponents.LORE);
            List<Component> combinedLore = new ArrayList<>();
            if (existingLore != null) combinedLore.addAll(existingLore.lines());
            for (String line : lore) combinedLore.add(Component.literal(line));
            display.set(DataComponents.LORE, new ItemLore(combinedLore));

            inv.setItem(i, display);
        }

        if (page > 0) inv.setItem(45, createGuiItem(Items.ARROW, "§e« Previous Page", List.of()));
        inv.setItem(48, createGuiItem(Items.BOOK, "§dHow to Sell on AH", List.of("§7Hold an item in your hand and run:", "§f/ah sell <price>")));
        inv.setItem(49, createGuiItem(Items.BARRIER, "§cBack to Account", List.of()));
        inv.setItem(50, createGuiItem(Items.EMERALD, "§aYour Balance: §f" + sym + fmt(getOrCreateAccount(player).balance), List.of()));
        if (start + perPage < serverData.auctions.size()) inv.setItem(53, createGuiItem(Items.ARROW, "§eNext Page »", List.of()));

        openReadOnlyMenu(player, inv, 6, "§8Auction House §8| §0Page " + (page + 1), (slot, button) -> {
            if (slot == 45 && page > 0) {
                openAuctionGui(player, page - 1);
            } else if (slot == 49) {
                openBalanceGui(player);
            } else if (slot == 53 && start + perPage < serverData.auctions.size()) {
                openAuctionGui(player, page + 1);
            } else if (slot >= 0 && slot < perPage && (start + slot) < serverData.auctions.size()) {
                AuctionListing listing = serverData.auctions.get(start + slot);
                if (listing.sellerUuid.equals(player.getUUID())) {
                    // Cancel own listing
                    serverData.auctions.remove(listing);
                    saveData();
                    ItemStack returned = deserializeStack(listing.itemNbt);
                    if (!player.getInventory().add(returned)) player.drop(returned, false);
                    player.sendSystemMessage(Component.literal("§d§lAH §8» §7Cancelled your auction listing and returned the item."));
                } else {
                    // Buy listing
                    PlayerAccount buyerAcc = getOrCreateAccount(player);
                    if (buyerAcc.balance < listing.price) {
                        player.sendSystemMessage(Component.literal("§c§lAH §8» §7You need §c" + sym + fmt(listing.price) + " §7to buy this item!"));
                        return;
                    }
                    serverData.auctions.remove(listing);
                    buyerAcc.balance -= listing.price;

                    double sellerPayout = listing.price * (1.0 - (config.auctionTaxPercentage / 100.0));
                    PlayerAccount sellerAcc = serverData.accounts.computeIfAbsent(
                            listing.sellerUuid,
                            id -> new PlayerAccount(listing.sellerName, config.startingBalance)
                    );
                    sellerAcc.balance += sellerPayout;
                    saveData();

                    ItemStack purchased = deserializeStack(listing.itemNbt);
                    if (!player.getInventory().add(purchased)) player.drop(purchased, false);

                    player.sendSystemMessage(Component.literal("§d§lAH §8» §7Bought item from §f" + listing.sellerName + " §7for §a" + sym + fmt(listing.price)));
                    ServerPlayer onlineSeller = player.getServer().getPlayerList().getPlayer(listing.sellerUuid);
                    if (onlineSeller != null) {
                        onlineSeller.sendSystemMessage(Component.literal("§d§lAH §8» §f" + player.getGameProfile().getName() + " §7bought your auction for §a" + sym + fmt(sellerPayout) + "§7!"));
                    }
                }
                openAuctionGui(player, page);
            }
        });
    }

    // ==================== 6. BOUNTY GUI (/bounty) ====================

    private static void openBountyGui(ServerPlayer player, int page) {
        SimpleContainer inv = new SimpleContainer(54);
        fillBottomBar(inv, 6);

        List<Map.Entry<UUID, Double>> activeBounties = serverData.bounties.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .toList();

        int perPage = 45;
        int start = page * perPage;
        String sym = config.currencySymbol;

        for (int i = 0; i < perPage && (start + i) < activeBounties.size(); i++) {
            Map.Entry<UUID, Double> entry = activeBounties.get(start + i);
            PlayerAccount targetAcc = serverData.accounts.get(entry.getKey());
            String name = targetAcc != null ? targetAcc.name : entry.getKey().toString().substring(0, 8);
            inv.setItem(i, createGuiItem(Items.SKELETON_SKULL, "§c§lTarget: §f" + name, List.of(
                    "§7Bounty Reward: §a" + sym + fmt(entry.getValue()),
                    "§7Kill this player to claim!"
            )));
        }

        if (page > 0) inv.setItem(45, createGuiItem(Items.ARROW, "§e« Previous Page", List.of()));
        inv.setItem(48, createGuiItem(Items.PAPER, "§6Place a Bounty", List.of("§7Run command:", "§f/bounty set <player> <amount>")));
        inv.setItem(49, createGuiItem(Items.BARRIER, "§cBack to Account", List.of()));
        if (start + perPage < activeBounties.size()) inv.setItem(53, createGuiItem(Items.ARROW, "§eNext Page »", List.of()));

        openReadOnlyMenu(player, inv, 6, "§8Active Bounties §8| §0Page " + (page + 1), (slot, button) -> {
            if (slot == 45 && page > 0) openBountyGui(player, page - 1);
            else if (slot == 49) openBalanceGui(player);
            else if (slot == 53 && start + perPage < activeBounties.size()) openBountyGui(player, page + 1);
        });
    }

    // ==================== GUI & ITEM UTILITIES ====================

    private static void openReadOnlyMenu(ServerPlayer player, Container container, int rows, String title, BiConsumer<Integer, Integer> clickHandler) {
        MenuType<?> type = switch (rows) {
            case 3 -> MenuType.GENERIC_9x3;
            case 4 -> MenuType.GENERIC_9x4;
            case 5 -> MenuType.GENERIC_9x5;
            default -> MenuType.GENERIC_9x6;
        };
        int maxSlot = rows * 9;

        player.openMenu(new SimpleMenuProvider((syncId, playerInv, p) -> new ChestMenu(type, syncId, playerInv, container, rows) {
            @Override
            public void clicked(int slotId, int button, ClickType clickType, Player clicker) {
                if (slotId >= 0 && slotId < maxSlot) {
                    clickHandler.accept(slotId, button);
                    return;
                }
                if (clickType == ClickType.QUICK_MOVE) return;
                super.clicked(slotId, button, clickType, clicker);
            }

            @Override
            public ItemStack quickMoveStack(Player p, int slot) {
                return ItemStack.EMPTY;
            }
        }, Component.literal(title)));
    }

    private static void fillBorder(SimpleContainer inv, int rows) {
        ItemStack pane = createGuiItem(Items.BLACK_STAINED_GLASS_PANE, " ", List.of());
        int size = rows * 9;
        for (int i = 0; i < size; i++) {
            if (i < 9 || i >= size - 9 || i % 9 == 0 || i % 9 == 8) {
                inv.setItem(i, pane);
            }
        }
    }

    private static void fillBottomBar(SimpleContainer inv, int rows) {
        ItemStack pane = createGuiItem(Items.GRAY_STAINED_GLASS_PANE, " ", List.of());
        int start = (rows - 1) * 9;
        for (int i = start; i < start + 9; i++) {
            inv.setItem(i, pane);
        }
    }

    private static ItemStack createGuiItem(Item item, String name, List<String> loreLines) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        if (!loreLines.isEmpty()) {
            List<Component> lore = loreLines.stream().map(line -> (Component) Component.literal(line)).toList();
            stack.set(DataComponents.LORE, new ItemLore(lore));
        }
        return stack;
    }

    private static Item resolveItem(String itemId) {
        ResourceLocation id = ResourceLocation.tryParse(itemId);
        if (id != null && BuiltInRegistries.ITEM.containsKey(id)) {
            return BuiltInRegistries.ITEM.getValue(id);
        }
        return Items.STONE;
    }

    private static String serializeStack(ItemStack stack) {
        return ItemStack.CODEC.encodeStart(NbtOps.INSTANCE, stack)
                .result()
                .map(Object::toString)
                .orElse(null);
    }

    private static ItemStack deserializeStack(String snbt) {
        try {
            CompoundTag tag = TagParser.parseCompoundFully(snbt);
            return ItemStack.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(ItemStack.EMPTY);
        } catch (Exception e) {
            return ItemStack.EMPTY;
        }
    }

    private static PlayerAccount getOrCreateAccount(ServerPlayer player) {
        PlayerAccount acc = serverData.accounts.computeIfAbsent(
                player.getUUID(),
                id -> new PlayerAccount(player.getGameProfile().getName(), config.startingBalance)
        );
        acc.name = player.getGameProfile().getName();
        return acc;
    }

    private static int getPlayerRank(UUID uuid) {
        List<Map.Entry<UUID, PlayerAccount>> sorted = serverData.accounts.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue().balance, a.getValue().balance))
                .toList();
        for (int i = 0; i < sorted.size(); i++) {
            if (sorted.get(i).getKey().equals(uuid)) return i + 1;
        }
        return sorted.size();
    }

    private static String fmt(double amount) {
        return MONEY_FMT.format(amount);
    }

    // ==================== CONFIG & DATA PERSISTENCE ====================

    private static void loadAllConfigs() {
        try {
            Files.createDirectories(CONFIG_DIR);

            if (Files.exists(CONFIG_PATH)) {
                try (Reader r = Files.newBufferedReader(CONFIG_PATH)) {
                    MainConfig loaded = GSON.fromJson(r, MainConfig.class);
                    if (loaded != null) config = loaded;
                }
            } else {
                config = new MainConfig();
                try (Writer w = Files.newBufferedWriter(CONFIG_PATH)) { GSON.toJson(config, w); }
            }

            if (Files.exists(SHOP_PATH)) {
                try (Reader r = Files.newBufferedReader(SHOP_PATH)) {
                    ShopConfig loaded = GSON.fromJson(r, ShopConfig.class);
                    if (loaded != null) shopConfig = loaded;
                }
            } else {
                shopConfig = ShopConfig.createDefault();
                try (Writer w = Files.newBufferedWriter(SHOP_PATH)) { GSON.toJson(shopConfig, w); }
            }

            if (Files.exists(SELL_PATH)) {
                try (Reader r = Files.newBufferedReader(SELL_PATH)) {
                    SellConfig loaded = GSON.fromJson(r, SellConfig.class);
                    if (loaded != null) sellConfig = loaded;
                }
            } else {
                sellConfig = SellConfig.createDefault();
                try (Writer w = Files.newBufferedWriter(SELL_PATH)) { GSON.toJson(sellConfig, w); }
            }
        } catch (Exception e) {
            LOGGER.error("Failed to load SumitECONOMY configs", e);
        }
    }

    private static void loadData() {
        try {
            if (Files.exists(DATA_PATH)) {
                try (Reader r = Files.newBufferedReader(DATA_PATH)) {
                    ServerData loaded = GSON.fromJson(r, ServerData.class);
                    if (loaded != null) serverData = loaded;
                }
            }
        } catch (Exception e) {
            LOGGER.error("Failed to load SumitECONOMY data", e);
        }
    }

    private static void saveData() {
        try {
            Files.createDirectories(CONFIG_DIR);
            try (Writer w = Files.newBufferedWriter(DATA_PATH)) {
                GSON.toJson(serverData, w);
            }
        } catch (Exception e) {
            LOGGER.error("Failed to save SumitECONOMY data", e);
        }
    }

    // ==================== JSON MODELS ====================

    public static class MainConfig {
        public String currencySymbol = "$";
        public double startingBalance = 1000.0;
        public double pvpStealPercentage = 10.0;
        public double minPvpStealAmount = 1.0;
        public int maxAuctionsPerPlayer = 5;
        public double auctionTaxPercentage = 5.0;
        public double minBountyAmount = 100.0;
    }

    public static class ShopConfig {
        public List<ShopCategory> categories = new ArrayList<>();

        public static ShopConfig createDefault() {
            ShopConfig cfg = new ShopConfig();

            // Category 1: Valuables
            ShopCategory valuables = new ShopCategory("§b§lValuables", "minecraft:diamond", 10);
            valuables.items.add(new ShopItem("minecraft:diamond", "Diamond", 300.0));
            valuables.items.add(new ShopItem("minecraft:emerald", "Emerald", 150.0));
            valuables.items.add(new ShopItem("minecraft:gold_ingot", "Gold Ingot", 80.0));
            valuables.items.add(new ShopItem("minecraft:iron_ingot", "Iron Ingot", 40.0));
            valuables.items.add(new ShopItem("minecraft:netherite_ingot", "Netherite Ingot", 3000.0));
            valuables.items.add(new ShopItem("minecraft:netherite_upgrade_smithing_template", "Netherite Upgrade", 2500.0));
            valuables.items.add(new ShopItem("minecraft:experience_bottle", "Bottle o' Enchanting", 100.0));
            cfg.categories.add(valuables);

            // Category 2: Tools & Weapons
            ShopCategory tools = new ShopCategory("§6§lTools & Weapons", "minecraft:netherite_sword", 11);
            tools.items.add(new ShopItem("minecraft:diamond_sword", "Diamond Sword", 650.0));
            tools.items.add(new ShopItem("minecraft:diamond_pickaxe", "Diamond Pickaxe", 950.0));
            tools.items.add(new ShopItem("minecraft:diamond_axe", "Diamond Axe", 950.0));
            tools.items.add(new ShopItem("minecraft:diamond_shovel", "Diamond Shovel", 350.0));
            tools.items.add(new ShopItem("minecraft:bow", "Bow", 250.0));
            tools.items.add(new ShopItem("minecraft:crossbow", "Crossbow", 400.0));
            tools.items.add(new ShopItem("minecraft:shield", "Shield", 200.0));
            tools.items.add(new ShopItem("minecraft:trident", "Trident", 4000.0));
            tools.items.add(new ShopItem("minecraft:mace", "Mace", 7500.0));
            cfg.categories.add(tools);

            // Category 3: PvP & Combat
            ShopCategory pvp = new ShopCategory("§c§lPvP & Combat", "minecraft:end_crystal", 13);
            pvp.items.add(new ShopItem("minecraft:end_crystal", "End Crystal", 1200.0));
            pvp.items.add(new ShopItem("minecraft:obsidian", "Obsidian", 150.0));
            pvp.items.add(new ShopItem("minecraft:respawn_anchor", "Respawn Anchor", 1500.0));
            pvp.items.add(new ShopItem("minecraft:glowstone", "Glowstone", 200.0));
            pvp.items.add(new ShopItem("minecraft:totem_of_undying", "Totem of Undying", 3500.0));
            pvp.items.add(new ShopItem("minecraft:golden_apple", "Golden Apple", 500.0));
            pvp.items.add(new ShopItem("minecraft:enchanted_golden_apple", "Enchanted Golden Apple", 8000.0));
            pvp.items.add(new ShopItem("minecraft:ender_pearl", "Ender Pearl", 120.0));
            pvp.items.add(new ShopItem("minecraft:chorus_fruit", "Chorus Fruit", 150.0));
            cfg.categories.add(pvp);

            // Category 4: Building Blocks
            ShopCategory blocks = new ShopCategory("§e§lBuilding Blocks", "minecraft:oak_log", 15);
            blocks.items.add(new ShopItem("minecraft:oak_log", "Oak Log", 15.0));
            blocks.items.add(new ShopItem("minecraft:cobblestone", "Cobblestone", 5.0));
            blocks.items.add(new ShopItem("minecraft:stone_bricks", "Stone Bricks", 10.0));
            blocks.items.add(new ShopItem("minecraft:glass", "Glass", 12.0));
            blocks.items.add(new ShopItem("minecraft:white_concrete", "White Concrete", 18.0));
            blocks.items.add(new ShopItem("minecraft:quartz_block", "Quartz Block", 45.0));
            blocks.items.add(new ShopItem("minecraft:sea_lantern", "Sea Lantern", 80.0));
            cfg.categories.add(blocks);

            // Category 5: Food & Farming
            ShopCategory food = new ShopCategory("§a§lFood & Farming", "minecraft:cooked_beef", 16);
            food.items.add(new ShopItem("minecraft:cooked_beef", "Steak", 25.0));
            food.items.add(new ShopItem("minecraft:golden_carrot", "Golden Carrot", 60.0));
            food.items.add(new ShopItem("minecraft:cooked_porkchop", "Cooked Porkchop", 25.0));
            food.items.add(new ShopItem("minecraft:bread", "Bread", 12.0));
            food.items.add(new ShopItem("minecraft:wheat_seeds", "Wheat Seeds", 10.0));
            food.items.add(new ShopItem("minecraft:sugar_cane", "Sugar Cane", 20.0));
            food.items.add(new ShopItem("minecraft:nether_wart", "Nether Wart", 50.0));
            cfg.categories.add(food);

            return cfg;
        }
    }

    public static class ShopCategory {
        public String title;
        public String icon;
        public int slot;
        public List<ShopItem> items = new ArrayList<>();

        public ShopCategory(String title, String icon, int slot) {
            this.title = title;
            this.icon = icon;
            this.slot = slot;
        }
    }

    public static class ShopItem {
        public String item;
        public String name;
        public double buyPrice;

        public ShopItem(String item, String name, double buyPrice) {
            this.item = item;
            this.name = name;
            this.buyPrice = buyPrice;
        }
    }

    public static class SellConfig {
        public boolean allowSelling = true;
        public boolean sellOnlyListedItems = true;
        public double defaultUnlistedPrice = 0.0;
        public Map<String, Double> prices = new LinkedHashMap<>();

        public static SellConfig createDefault() {
            SellConfig cfg = new SellConfig();
            cfg.prices.put("minecraft:diamond", 200.0);
            cfg.prices.put("minecraft:emerald", 100.0);
            cfg.prices.put("minecraft:gold_ingot", 50.0);
            cfg.prices.put("minecraft:iron_ingot", 25.0);
            cfg.prices.put("minecraft:netherite_ingot", 2200.0);
            cfg.prices.put("minecraft:obsidian", 40.0);
            cfg.prices.put("minecraft:cooked_beef", 10.0);
            cfg.prices.put("minecraft:sugar_cane", 8.0);
            cfg.prices.put("minecraft:nether_wart", 20.0);
            cfg.prices.put("minecraft:rotten_flesh", 2.0);
            cfg.prices.put("minecraft:bone", 5.0);
            cfg.prices.put("minecraft:gunpowder", 12.0);
            cfg.prices.put("minecraft:ender_pearl", 35.0);
            return cfg;
        }
    }

    public static class ServerData {
        public Map<UUID, PlayerAccount> accounts = new HashMap<>();
        public List<AuctionListing> auctions = new ArrayList<>();
        public Map<UUID, Double> bounties = new HashMap<>();
    }

    public static class PlayerAccount {
        public String name;
        public double balance;

        public PlayerAccount(String name, double balance) {
            this.name = name;
            this.balance = balance;
        }
    }

    public static class AuctionListing {
        public UUID listingId;
        public UUID sellerUuid;
        public String sellerName;
        public String itemNbt;
        public double price;
        public long createdAt;

        public AuctionListing(UUID listingId, UUID sellerUuid, String sellerName, String itemNbt, double price, long createdAt) {
            this.listingId = listingId;
            this.sellerUuid = sellerUuid;
            this.sellerName = sellerName;
            this.itemNbt = itemNbt;
            this.price = price;
            this.createdAt = createdAt;
        }
    }
                                                                          }
