import imgui.*;
import imgui.type.ImInt;
public class EditorFontSmoke {
 public static void main(String[] args) {
  ImGui.createContext();
  ImGuiIO io=ImGui.getIO();io.setIniFilename(null);io.setDisplaySize(256,256);
  var atlas=io.getFonts(); var base=atlas.addFontDefault(); var second=atlas.addFontDefault();
  atlas.getTexDataAsRGBA32(new ImInt(),new ImInt()); var unloaded=new ImFont();
  if(unloaded.isLoaded())throw new AssertionError();
  for(int i=0;i<100;i++){
   ImGui.newFrame(); ImGui.begin("Scene Editor"); long original=ImGui.getFont().ptr;
   for(var f:new ImFont[]{second,unloaded,new ImFont(0),null}){
    ImGui.pushFont(f);
    if(ImGui.getFont().ptr!=(f==second?second.ptr:original))throw new AssertionError();
    ImGui.text("Objects");ImGui.popFont();
   }
   ImGui.end(); ImGui.render();
  }
  unloaded.destroy(); ImGui.destroyContext(); System.out.println("100 native frames OK");
 }
}
