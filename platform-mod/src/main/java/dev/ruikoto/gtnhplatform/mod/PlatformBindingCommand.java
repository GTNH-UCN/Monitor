package dev.ruikoto.gtnhplatform.mod;

import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Supplier;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.common.util.FakePlayer;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.ruikoto.gtnhplatform.game.BindingReporter;
import dev.ruikoto.gtnhplatform.game.BindingReporter.Outcome;
import dev.ruikoto.gtnhplatform.game.BindingReporter.Ticket;

/** 仅将当前在线玩家本人的绑定码交给后台上报。所有游戏对象留在游戏线程。 */
final class PlatformBindingCommand extends CommandBase {

    private final MinecraftServer server;
    private final Supplier<BindingReporter> reporter;
    private final Map<EntityPlayerMP, Ticket> pending = new IdentityHashMap<>();

    PlatformBindingCommand(MinecraftServer server, Supplier<BindingReporter> reporter) {
        this.server = server;
        this.reporter = reporter;
    }

    @Override
    public String getCommandName() {
        return "gtnhbind";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/gtnhbind <绑定码>";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return sender instanceof EntityPlayerMP && eligible((EntityPlayerMP) sender);
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (!canCommandSenderUseCommand(sender)) {
            return;
        }
        EntityPlayerMP player = (EntityPlayerMP) sender;
        if (args.length != 1 || !BindingReporter.validCode(args[0])) {
            throw new WrongUsageException(getCommandUsage(player));
        }
        if (pending.containsKey(player)) {
            player.addChatMessage(new ChatComponentText("正在等待绑定回执，请返回原网页查看。"));
            return;
        }
        BindingReporter service = reporter.get();
        Ticket ticket = service == null || pending.size() >= 24 ? null : service.offer(player.getUniqueID(), args[0]);
        if (ticket == null) {
            player.addChatMessage(new ChatComponentText("绑定上报暂不可用，请稍后重试。"));
            return;
        }
        pending.put(player, ticket);
        player.addChatMessage(new ChatComponentText("绑定码已进入上报队列，请在原网页会话确认。"));
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        Ticket ticket = pending.remove(event.player);
        if (ticket != null) {
            ticket.cancel();
        }
    }

    @SubscribeEvent
    public void replies(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Iterator<Map.Entry<EntityPlayerMP, Ticket>> iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<EntityPlayerMP, Ticket> entry = iterator.next();
            Outcome result = entry.getValue().outcome();
            if (result != null) {
                if (eligible(entry.getKey()) && result != Outcome.CANCELLED) {
                    entry.getKey().addChatMessage(new ChatComponentText(message(result)));
                }
                iterator.remove();
            }
        }
    }

    void stop() {
        pending.values().forEach(Ticket::cancel);
        pending.clear();
    }

    private boolean eligible(EntityPlayerMP player) {
        if (!server.isServerInOnlineMode() || player instanceof FakePlayer || player.playerNetServerHandler == null
            || player.getGameProfile().getId() == null || !player.getGameProfile().getId().equals(player.getUniqueID())) {
            return false;
        }
        NetworkManager connection = player.playerNetServerHandler.netManager;
        return connection != null && connection.isChannelOpen() && !connection.isLocalChannel()
            && server.getConfigurationManager().playerEntityList.stream().anyMatch(online -> online == player);
    }

    private static String message(Outcome outcome) {
        switch (outcome) {
            case REPORTED:
                return "身份已上报，请在发起绑定的网页会话确认。";
            case REJECTED:
                return "平台拒绝了绑定码，请检查原网页的绑定状态。";
            case UNKNOWN:
                return "暂未收到绑定回执，请先检查原网页状态。";
            default:
                return "绑定上报暂不可用，请稍后重试。";
        }
    }
}
