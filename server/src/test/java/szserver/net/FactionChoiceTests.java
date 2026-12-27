package szserver.net;

import java.nio.file.*;import java.util.*;import szserver.world.World;

public final class FactionChoiceTests {
    public static void main(String[] args)throws Exception{
        Path configs=Path.of(args[0]).resolve("faction-configs"),file=configs.resolve("assets/bundle/alliances.json");Files.createDirectories(file.getParent());
        Files.writeString(file,"{\"alliances\":[{\"id\":\"stalkers\",\"selection_config\":{\"allianceSelectionActions\":[{\"positionOnSelection\":{\"location\":\"a\",\"pos\":[1.5,67,-2.5]}},{\"rules\":[]}]}},// comment\n{\"id\":\"duty\",\"selection_config\":{}}]}");
        var choice=new FactionChoice(configs);
        if(!new World.Vec(1.5,67,-2.5).equals(choice.start("stalker"))||choice.start("bandit")!=null||choice.start("duty")!=null)throw new AssertionError("start places "+choice.starts());
        byte[] raw=FactionChoice.open();if(raw.length<3||raw[raw.length-3]!=1||raw[raw.length-2]!=1||raw[raw.length-1]!=0)throw new AssertionError("window packet");
        if(new FactionChoice(configs.resolve("none")).start("stalker")!=null)throw new AssertionError("missing file");
        System.out.println("PASS faction choice: start places, window packet");
    }
}
