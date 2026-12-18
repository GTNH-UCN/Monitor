package dev.ruikoto.gtnhplatform.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.Collections;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;

import dev.ruikoto.gtnhplatform.game.GameProtocol.Fault;
import dev.ruikoto.gtnhplatform.game.GameProtocol.Frame;

final class BasicDrainFaultsTest {

    @Test
    void successfulDrainRecoversOnlyThePreviouslyObservedPowerFault() {
        BasicDrainFaults faults = new BasicDrainFaults();
        assertNull(faults.transition(GameProtocolTest.A, false, true));
        String electric = faults.transition(GameProtocolTest.A, false, false);
        assertEquals("electric_power_loss", electric);
        faults.apply(GameProtocolTest.A, electric, false);
        assertNull(faults.transition(GameProtocolTest.A, false, false));

        String steam = faults.transition(GameProtocolTest.B, true, false);
        assertEquals("steam_supply_loss", steam);
        faults.apply(GameProtocolTest.B, steam, false);
        assertEquals(electric, faults.transition(GameProtocolTest.A, false, true));
        faults.apply(GameProtocolTest.A, electric, true);
        assertNull(faults.transition(GameProtocolTest.A, false, true));
        assertEquals(steam, faults.transition(GameProtocolTest.B, true, true));
    }

    @Test
    void aDroppedFrameCanUndoTransitionsInReverseAndLaterReportAnotherFault() {
        BasicDrainFaults faults = new BasicDrainFaults();
        String electric = faults.transition(GameProtocolTest.A, false, false);
        faults.apply(GameProtocolTest.A, electric, false);
        faults.apply(GameProtocolTest.A, electric, true);

        faults.rollback(Arrays.asList(
            new Fault(GameProtocolTest.A, 1, 21, GameProtocolTest.TIME, electric, false, "drainEnergyForProcess"),
            new Fault(GameProtocolTest.A, 2, 22, GameProtocolTest.TIME + 50, electric, true, "drainEnergyForProcess_succeeded")));
        assertNull(faults.transition(GameProtocolTest.A, false, true));
        assertEquals(electric, faults.transition(GameProtocolTest.A, false, false));
    }

    @Test
    void briefOutageAndRecoveryKeepOrderAndIdentityInOneFrame() {
        BasicDrainFaults faults = new BasicDrainFaults();
        String steam = faults.transition(GameProtocolTest.A, true, false);
        Fault trigger = new Fault(GameProtocolTest.A, 1, 21, GameProtocolTest.TIME, steam, false, "drainEnergyForProcess");
        faults.apply(GameProtocolTest.A, steam, false);
        String recovered = faults.transition(GameProtocolTest.A, true, true);
        Fault recovery = new Fault(GameProtocolTest.A, 2, 22, GameProtocolTest.TIME + 50, recovered, true,
            "drainEnergyForProcess_succeeded");
        Frame frame = new Frame(21, 41, GameProtocolTest.TIME + 1000, Collections.emptyList(), Arrays.asList(trigger, recovery),
            Collections.emptyList(), Collections.emptyList());
        JsonArray events = GameProtocol.parse(GameProtocol.batch(GameProtocolTest.SOURCE, 1, frame)).getAsJsonArray("events");
        assertEquals("triggered", events.get(0).getAsJsonObject().get("phase").getAsString());
        assertEquals("recovered", events.get(1).getAsJsonObject().get("phase").getAsString());
        assertEquals(steam, events.get(1).getAsJsonObject().get("faultId").getAsString());
        assertEquals("22", events.get(1).getAsJsonObject().get("gameTick").getAsString());
    }
}
