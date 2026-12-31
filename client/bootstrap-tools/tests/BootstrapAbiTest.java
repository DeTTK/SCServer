/** Resolve every generated dynamic packet without initializing the game. */
public final class BootstrapAbiTest {
 public static void main(String[] args)throws Exception {
  for(String name:new String[]{"LegacyAdapter","CommandRequest","CommandCatalog","TuningRequest","TuningReply","FpvInput","FpvSnapshot","PlayerAnimation","MedicineUse","VehicleInput","VehicleSnapshot","VrWeapon","VrWeaponReply","VrBolt","FunnelImpact","FunnelImpactReady","BoltImpact","BoltImpactReady","WeaponAction","WeaponActionReady","NearbyPlayers","NearbyPlayersReady","FriendListReady","ProfileEquipment","ProfileEquipmentReady"})Class.forName("szmods.bridge."+name,false,BootstrapAbiTest.class.getClassLoader());
  Class.forName("exbo.stalcraft.engine.model.lktk.JNI",false,BootstrapAbiTest.class.getClassLoader());
  try (var input = CustomLoadingScreen.class.getResourceAsStream("/szcustom/loading.gif")) {
   if (input == null) throw new AssertionError("Missing startup GIF in bootstrap.jar");
   if (CustomLoadingScreen.decode(input).frames.length < 2) throw new AssertionError("Startup GIF is not animated");
  }
  for (String name : new String[]{"MapExport", "MapExportCycles", "MapExportSky", "MapExportSnow"})
   Class.forName("sz.compat." + name, false, BootstrapAbiTest.class.getClassLoader());
  try (var input = BootstrapAbiTest.class.getResourceAsStream("/szcustom/cycles.py")) {
   if (input == null || input.read() == -1) throw new AssertionError("Missing Cycles exporter in bootstrap.jar");
  }
  // The client filters the region catalogue during startup, before a server can send winter=true.
  try (var flags = BootstrapAbiTest.class.getResourceAsStream("/assets/bundle/forced_feature_flags")) {
   if (flags == null || !new String(flags.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
           .lines().map(String::strip).toList().contains("feature/snow"))
    throw new AssertionError("Native winter region support is missing from the player bootstrap");
  }
  System.out.println("Bootstrap generated packet ABI: PASS");
  System.out.println("Packaged startup animation: PASS");
 }
}
