import java.nio.file.*;
import java.util.*;
import java.lang.instrument.*;
import java.lang.invoke.*;
/** Run against a disposable connected QA client with Scene Editor open and chunk (0,0) loaded. */
@SuppressWarnings({"unchecked","rawtypes"})
public final class SceneMeshLiveTest {
 public static void main(String[] args) throws Exception {
  if(args.length!=3)throw new IllegalArgumentException("Expected QA client PID, agent jar, empty result directory");
  Path directory=Path.of(args[2]).toAbsolutePath();
  Files.createDirectories(directory);
  var output=directory.resolve("result.txt");
  if(Files.exists(output))throw new IllegalArgumentException("Result already exists");
  var vm=com.sun.tools.attach.VirtualMachine.attach(args[0]);
  try {vm.loadAgent(Path.of(args[1]).toAbsolutePath().toString(), directory.toString());}
  finally {vm.detach();}
  long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
  while(System.nanoTime()<deadline){
   if(Files.isRegularFile(output)){
    String result=Files.readString(output);
    if(result.startsWith("PASS")){System.out.println(result);return;}
    if(!result.isEmpty())throw new AssertionError(result);
   }
   Thread.sleep(100);
  }
  throw new AssertionError("Scene mesh readback timed out");
 }
 public static void agentmain(String directory, Instrumentation inst) throws Exception {
  Path q=Path.of(directory);
  var boot=Arrays.stream(inst.getAllLoadedClasses()).filter(c->c.getName().equals("StandardJvmBootstrap")).findFirst().orElseThrow();
  var queue=boot.getDeclaredField("CONTROL_QUEUE"); queue.setAccessible(true);
  ((Queue<Runnable>)queue.get(null)).add(()->{
   try {
    var editor=Class.forName("1540543037");
    var current=MethodHandles.publicLookup().findStatic(editor,"volatile",MethodType.methodType(editor)).invoke();
    var type=Class.forName("775872119");
    var mode=type.getConstructor(editor).newInstance(current);
    var group=Class.forName("1919451700");
    var selected=group.getField("instanceof");

    var go=Class.forName("1886271463");
    var meshMode=Class.forName("352457865");
    var modeller=meshMode.getConstructor(editor).newInstance(current);
    var def=Class.forName("1814125595");
    var desc=def.getMethod("throws",String.class).invoke(null,"sr_model_live");
    var obj=MethodHandles.publicLookup().findVirtual(def,"int",MethodType.methodType(go)).invoke(desc);
    var state=Class.forName("980961458");
    var context=state.getConstructor(go,meshMode).newInstance(obj,modeller);
    checkKnife(q,state,go,obj,meshMode,modeller);
    checkContextActions(q, state, go, obj, meshMode, modeller);
    var mesh=Class.forName("1126738422").getConstructor().newInstance();state.getField("new").set(context,mesh);
    var vertices=(List)mesh.getClass().getField("continue").get(mesh);
    var vec=Class.forName("1987590071").getConstructor(float.class,float.class,float.class);
    var vt=Class.forName("239386075");var v=Class.forName("1244167323").getConstructor(vt,vt);
    for(float[] p:List.of(new float[]{1,0,0},new float[]{0,1,0},new float[]{0,0,1}))vertices.add(v.newInstance(vec.newInstance(p[0],p[1],p[2]),vec.newInstance(0f,1f,0f)));
    ((List)mesh.getClass().getField("enum").get(mesh)).add(Class.forName("686118420").getConstructor(List.class).newInstance(vertices));
    var lib=Class.forName("sz.compat.SceneLibrary");
    var export=lib.getDeclaredMethod("exportMesh",Object.class,Path.class);export.setAccessible(true);
    Path out=q.resolve("mesh-"+UUID.randomUUID()+".lgo");export.invoke(null,context,out);
    var load=lib.getDeclaredMethod("load",Object.class,Path.class);load.setAccessible(true);load.invoke(null,mode,out);
    var restored=(List)selected.get(type.getField("catch").get(mode));if(restored.size()!=1)throw new AssertionError();
    var nbt=Class.forName("98008865");var root=Class.forName("1464336358").getMethod("strictfp",byte[].class);
    var listType=Class.forName("1553799403");Object saved=MethodHandles.publicLookup().findVirtual(nbt,"public",MethodType.methodType(listType,String.class)).invoke(root.invoke(null,(Object)Files.readAllBytes(out)),"objects");
    var first=((List)listType.getField("for").get(saved)).get(0);
    var bh=MethodHandles.publicLookup().findVirtual(nbt,"strictfp",MethodType.methodType(nbt,String.class)).invoke(first,"bh");
    byte[] data=(byte[])MethodHandles.publicLookup().findVirtual(nbt,"double",MethodType.methodType(byte[].class,String.class)).invoke(bh,"meshData");if(data.length<16)throw new AssertionError("mesh lost");
    editor.getField("boolean").set(current,Class.forName("618199204").getField("GAME_OBJECTS").get(null));
    var active=MethodHandles.publicLookup().findVirtual(editor,"extends",MethodType.methodType(Class.forName("1254665047"))).invoke(current);
    load.invoke(null,active,out);
    checkHierarchyPaste(active, type, group, selected, go, obj);
    load.invoke(null,active,out);
    type.getMethod("char").invoke(active); Object set=type.getField("instanceof").get(active);
    Object entry=((List)selected.get(set)).get(0);
    Class<?> tr=Class.forName("447252483");Class<?>[] args=new Class[16];Arrays.fill(args,float.class);
    entry.getClass().getField("float").set(entry,tr.getConstructor(args).newInstance(1f,0f,0f,0f,0f,1f,0f,0f,0f,0f,1f,0f,6f,65f,6f,1f));
    Object pasted=entry.getClass().getField("boolean").get(entry);
    UUID id=(UUID)MethodHandles.publicLookup().findVirtual(go,"const",MethodType.methodType(UUID.class)).invoke(pasted);
    Files.writeString(q.resolve("mesh-id"),id.toString()); Files.write(q.resolve("mesh-expected"),data);
    type.getMethod("case",group).invoke(active,set);
    Queue<Runnable> events=(Queue<Runnable>)queue.get(null);
    java.util.concurrent.CompletableFuture.delayedExecutor(3,java.util.concurrent.TimeUnit.SECONDS).execute(()->events.add(()->{
     try{
      var game=Class.forName("1402131154");Object mc=MethodHandles.publicLookup().findStatic(game,"try",MethodType.methodType(game)).invoke();
      var wf=game.getDeclaredField("g");wf.setAccessible(true);var forest=Class.forName("493563411");
      Object tree=forest.getMethod("try",Class.forName("1500514786")).invoke(null,wf.get(mc));
      Object live=forest.getMethod("throws",UUID.class).invoke(tree,id);
      if(live==null)throw new AssertionError("Server did not return pasted mesh "+id);
      Object behavior=go.getField("byte").get(live);
      var cb=Class.forName("1206100213");var answer=new java.util.concurrent.CompletableFuture<Object>();
      Object listener=java.lang.reflect.Proxy.newProxyInstance(cb.getClassLoader(),new Class[]{cb},(pr,m,a)->{
       if(m.getDeclaringClass()==Object.class)return switch(m.getName()){case "hashCode" -> System.identityHashCode(pr); case "equals" -> pr==a[0];default -> "MeshProbe";};
       try{byte[] raw=(byte[])Class.forName("725415738").getField("public").get(a[0]);
        var read=lib.getDeclaredMethod("readBehavior",Object.class,byte[].class);read.setAccessible(true);answer.complete(read.invoke(null,behavior,raw));}
       catch(Throwable ex){answer.completeExceptionally(ex);}return null;});
      var request=Class.forName("223540282");request.getMethod("byte",cb).invoke(request.getConstructor(UUID.class).newInstance(id),listener);
      answer.orTimeout(10,java.util.concurrent.TimeUnit.SECONDS);
      answer.whenComplete((reply,error)->{try{
        if(error!=null)throw new AssertionError(error);
        byte[] actual=(byte[])MethodHandles.publicLookup().findVirtual(nbt,"double",MethodType.methodType(byte[].class,String.class)).invoke(reply,"meshData");
        if(!Arrays.equals(data,actual))throw new AssertionError("server mesh mismatch "+actual.length+" expected "+data.length);
        Files.writeString(q.resolve("result.txt"),"PASS mesh pasted and read from server "+id+" meshData="+data.length+" file="+out);
      }catch(Throwable failure){try{Files.writeString(q.resolve("result.txt"),"FAIL read: "+failure);}catch(Exception ignored){}}});
     }catch(Throwable failure){try{Files.writeString(q.resolve("result.txt"),"FAIL paste: "+failure);}catch(Exception ignored){}}
    }));
   } catch(Throwable t){var w=new java.io.StringWriter();t.printStackTrace(new java.io.PrintWriter(w));try{Files.writeString(q.resolve("result.txt"),w.toString());}catch(Exception ignore){}}
  });
 }
 private static void checkKnife(Path qa, Class<?> state, Class<?> go, Object template,
                               Class<?> mode, Object modeller) throws Throwable {
    Object context = state.getConstructor(go,mode).newInstance(template,modeller);
    var mesh = Class.forName("1126738422").getConstructor().newInstance();
    var ops = Class.forName("681159324").getConstructor(mesh.getClass()).newInstance(mesh);
    state.getField("new").set(context,mesh);
    state.getField("volatile").set(context,ops);
    var path = qa.resolve("cube.obj");
    StringBuilder obj = new StringBuilder();
    for (int z : List.of(0,4))
        for (String xy : List.of("0 0","4 0","4 4","0 4")) obj.append("v ").append(xy).append(" ").append(z).append("\n");
    obj.append("vt 0 0\nvt 1 0\nvt 1 1\nvt 0 1\nvn 0 0 1\n");
    for (int[] face : List.of(new int[]{4,3,2,1},new int[]{5,6,7,8},new int[]{1,2,6,5},
            new int[]{2,3,7,6},new int[]{3,4,8,7},new int[]{4,1,5,8})) {
        obj.append("f");
        for (int i=0;i<4;i++) obj.append(" ").append(face[i]).append("/").append(i+1).append("/1");
        obj.append("\n");
    }
    Files.writeString(path,obj);
    var file = Class.forName("1441293308");
    var vector = Class.forName("1987590071");
    file.getMethod("import",ops.getClass(),Class.forName("239386075"),String.class)
            .invoke(file.getConstructor(mode).newInstance(modeller),ops,vector.getConstructor().newInstance(),path.toString());
    var tool = Class.forName("680544040");
    Object knife = tool.getConstructor(mode).newInstance(modeller);
    Object edge = ((List<?>)mesh.getClass().getField("switch").get(mesh)).get(0);
    Object cursor = edge.getClass().getMethod("do",edge.getClass(),float.class).invoke(edge,null,.1f);
    Object target = Class.forName("1719080198").getConstructor(Class.forName("1656108768")).newInstance(edge);
    tool.getField("goto").set(knife,Class.forName("1740557113").getConstructor(Object.class,Object.class).newInstance(cursor,target));
    Object io = Class.forName("imgui.ImGui").getMethod("getIO").invoke(null);
    boolean previous = (boolean)io.getClass().getMethod("getKeyShift").invoke(io);
    try {
        io.getClass().getMethod("setKeyShift",boolean.class).invoke(io,true);
        tool.getMethod("catch",int.class).invoke(null,1);
        tool.getMethod("catch",int.class).invoke(null,1);
        tool.getMethod("char",state).invoke(knife,context);
        int faces = ((List<?>)mesh.getClass().getField("enum").get(mesh)).size();
        if (faces!=18) throw new AssertionError("Native multi-cut produced "+faces+" faces");
    } finally {
        io.getClass().getMethod("setKeyShift",boolean.class).invoke(io,false);
        Class.forName("sz.compat.ModellerKnife").getMethod("frame").invoke(null);
        io.getClass().getMethod("setKeyShift",boolean.class).invoke(io,previous);
    }
 }
 private static void checkContextActions(Path qa, Class<?> state, Class<?> go, Object template,
                                         Class<?> mode, Object modeller) throws Throwable {
    var menu = Class.forName("sz.compat.ModellerMenu");
    var actionType = Class.forName("sz.compat.ModellerMenu$Action");
    var panel = menu.getDeclaredMethod("panel", Object.class, actionType);
    var enabled = menu.getDeclaredMethod("enabled", Object.class, Object.class, actionType);
    var apply = menu.getDeclaredMethod("apply", Object.class, Object.class, actionType);
    for (var method : List.of(panel,enabled,apply)) method.setAccessible(true);
    var path = qa.resolve("quad.obj");
    Files.writeString(path, "v 0 0 0\nv 2 0 0\nv 2 2 0\nv 0 2 0\nvt 0 0\nvt 1 0\nvt 1 1\nvt 0 1\nvn 0 0 1\nf 1/1/1 2/2/1 3/3/1 4/4/1\n");
    var fileTool = Class.forName("1441293308");
    var importer = fileTool.getConstructor(mode).newInstance(modeller);
    var select = Class.forName("653947343");
    for (Object action : actionType.getEnumConstants()) {
        Object context = state.getConstructor(go,mode).newInstance(template,modeller);
        Object fresh = Class.forName("1126738422").getConstructor().newInstance();
        state.getField("new").set(context,fresh);
        state.getField("volatile").set(context,Class.forName("681159324").getConstructor(fresh.getClass()).newInstance(fresh));
        var ops = state.getField("volatile").get(context);
        var mesh = state.getField("new").get(context);
        var tool = panel.invoke(null,modeller,action);
        fileTool.getMethod("import",ops.getClass(),Class.forName("239386075"),String.class)
                .invoke(importer,ops,Class.forName("1987590071").getConstructor().newInstance(),path.toString());
        state.getField("goto").set(context,Class.forName("1984086257").getField("Selection").get(null));
        state.getMethod("break",select).invoke(context,select.getField("Face").get(null));
        if ((boolean)enabled.invoke(null,context,tool,action)) throw new AssertionError("Action enabled on empty selection");
        var faces = (List)mesh.getClass().getField("enum").get(mesh);
        if (faces.size()!=1) throw new AssertionError("Quad fixture failed");
        state.getMethod("assert",Collection.class).invoke(context,List.copyOf(faces));
        if (!(boolean)enabled.invoke(null,context,tool,action)) throw new AssertionError("Unavailable for selected face: "+action);
        apply.invoke(null,context,tool,action);
        if (action.toString().equals("REMOVE") && !faces.isEmpty() ||
                action.toString().equals("SUBDIVIDE") && faces.size()<=1)
            throw new AssertionError("No topology change: "+action);
    }
 }
 private static void checkHierarchyPaste(Object active, Class<?> mode, Class<?> group,
                                         java.lang.reflect.Field entries, Class<?> go, Object template) throws Throwable {
    var entryType = Class.forName("1064725133");
    var getId = MethodHandles.publicLookup().findVirtual(go, "const", MethodType.methodType(UUID.class));
    var copy = go.getMethod("static", UUID.class);
    var parent = go.getField("throw");
    var object = entryType.getField("boolean");
    var packetParent = entryType.getField("new");
    var external = UUID.randomUUID();
    for (boolean reverse : List.of(false, true)) {
        var root = copy.invoke(template, UUID.randomUUID());
        var child = copy.invoke(template, UUID.randomUUID());
        var leaf = copy.invoke(template, UUID.randomUUID());
        parent.set(root, external);
        parent.set(child, getId.invoke(root));
        parent.set(leaf, getId.invoke(child));
        Object input = group.getConstructor().newInstance();
        var rows = (List)entries.get(input);
        for (Object node : reverse ? List.of(leaf,child,root) : List.of(root,child,leaf))
            rows.add(entryType.getConstructor(go).newInstance(node));
        mode.getField("catch").set(active, input);
        mode.getMethod("char").invoke(active);
        var clones = (List)entries.get(mode.getField("instanceof").get(active));
        if (clones.size()!=3) throw new AssertionError("Hierarchy paste lost nodes");
        var rootCopy = clones.get(reverse ? 2 : 0);
        var childCopy = clones.get(1);
        var leafCopy = clones.get(reverse ? 0 : 2);
        for (var link : List.of(List.of(rootCopy,external),
                List.of(childCopy,getId.invoke(object.get(rootCopy))),
                List.of(leafCopy,getId.invoke(object.get(childCopy))))) {
            if (!link.get(1).equals(packetParent.get(link.get(0))) ||
                    !link.get(1).equals(parent.get(object.get(link.get(0)))))
                throw new AssertionError("Clipboard parent points outside cloned hierarchy");
        }
        if (getId.invoke(object.get(rootCopy)).equals(getId.invoke(root)) ||
                !parent.get(child).equals(getId.invoke(root))) throw new AssertionError("Clipboard source changed");
    }
 }
}
