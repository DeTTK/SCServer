import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.util.List;
import sz.compat.HandbookPreview;
import sz.compat.NbtListSize;
import sz.compat.TracerVisibility;

public final class DecemberResourceTests {
    public static void main(String[] args) throws Exception {
        testDds();
        testFontAtlas();
        testUpgradeAudio();
        testSceneBehavior();
        testModellerMesh();
        testKnife();
        var formatLocale = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT);
        try {
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, java.util.Locale.GERMANY);
            testModellerObj();
        } finally {
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, formatLocale);
        }
        Class<?> formats=Class.forName("701021433");
        int[][] expected={{36492,6408,5121,16},{36495,6407,5131,16},{36494,6407,5131,16},{36284,8194,5120,8},{36286,33319,5120,16}};
        String[] names={"BC7","BC6H_UF16","BC6H_SF16","DXN_X_SIGNED","DXN_XY_SIGNED"};
        for(int i=0;i<names.length;i++){
            Object format=formats.getMethod("valueOf",String.class).invoke(null,names[i]);
            check(((Enum<?>)format).ordinal()==15+i && formats.getField(names[i]).get(null)==format);
            int k=0;
            for(String field:List.of("while","void","public","native"))check(formats.getField(field).getInt(format)==expected[i][k++]);
            check(formats.getField("goto").getBoolean(format));
            check((int)formats.getMethod("interface",int.class,int.class,int.class).invoke(format,0,7,5)==expected[i][3]*4);
        }
        check(((Enum<?>)formats.getField("DXT5").get(null)).ordinal()==6);
        Class<?> scanner=Class.forName("15590086");
        check(((Enum<?>)scanner.getField("SCANNERS").get(null)).ordinal()==6 && scanner.getEnumConstants().length==7);
        for(String n:List.of("752781592","589727557","1546247182","461724456","1765727798","BscpHandbookItem"))
            Class.forName(n,false,scanner.getClassLoader()).getDeclaredMethods();

        var data=new ByteArrayOutputStream(); var output=new DataOutputStream(data);
        output.writeByte(1);output.writeInt(300);output.write(new byte[300]);
        var type=Class.forName("1553799403");var tag=type.getConstructor().newInstance();
        type.getMethod("if",DataInput.class,int.class).invoke(tag,new DataInputStream(new ByteArrayInputStream(data.toByteArray())),0);
        check(((List<?>)type.getField("for").get(tag)).size()==300 && NbtListSize.initialCapacity(300,(byte)1)==256);
        check(NbtListSize.initialCapacity(0,(byte)0)==0);
        for(int n:new int[]{-1,16_777_217,1}){
            try {NbtListSize.initialCapacity(n,(byte)(n==1?0:1));throw new AssertionError();}
            catch(IllegalArgumentException expectedError){}
        }

        var article=JsonParser.parseString("{\"previewModel\":{\"image\":{\"path\":\"a\",\"width\":40,\"height\":20}},\"images\":[{\"path\":\"b\"}]}").getAsJsonObject();
        check(HandbookPreview.images(article,"images").size()==2 && article.getAsJsonArray("images").size()==1 && HandbookPreview.model(article,"previewModel")==null);
        article.add("previewModel",JsonParser.parseString("{\"item\":\"123\"}"));check(Integer.valueOf(123).equals(Class.forName("BscpHandbookItem").getMethod("resolve",JsonObject.class).invoke(null,article)) && HandbookPreview.model(article,"previewModel")==null);
        article.add("previewModel",JsonParser.parseString("{\"model\":\"legacy\"}"));check(HandbookPreview.model(article,"previewModel")==article.getAsJsonObject("previewModel"));
        Object p=new Object(), other=new Object();
        check(TracerVisibility.visible(0,other,p) && TracerVisibility.visible(1,p,p) && !TracerVisibility.visible(1,other,p) && !TracerVisibility.visible(1,null,null) && !TracerVisibility.visible(2,p,p));
        System.out.println("December resource compatibility: PASS");
    }
    @SuppressWarnings("unchecked")
    private static void testModellerMesh() throws Exception {
        var geometry = Class.forName("1126738422");
        var vector = Class.forName("1987590071").getConstructor(float.class, float.class, float.class);
        Object mesh = geometry.getConstructor().newInstance(), pivot = vector.newInstance(8f, 4f, -2f);
        var encode = Class.forName("sz.compat.SceneLibrary").getDeclaredMethod("meshBytes", Object.class, Object.class);
        encode.setAccessible(true);
        try {
            encode.invoke(null, mesh, pivot);
            throw new AssertionError("Empty mesh accepted");
        } catch (java.lang.reflect.InvocationTargetException e) {
            check(e.getCause() instanceof IOException);
        }
        var vertices = new java.util.ArrayList<>();
        for (float[] point : List.of(new float[]{9,4,-2},new float[]{8,5,-2},new float[]{8,4,-1}))
            vertices.add(Class.forName("1244167323").getConstructor(Class.forName("239386075"),Class.forName("239386075")).newInstance(vector.newInstance(point[0],point[1],point[2]), vector.newInstance(0f,1f,0f)));
        ((List<Object>)geometry.getField("continue").get(mesh)).addAll(vertices);
        ((List<Object>)geometry.getField("enum").get(mesh)).add(Class.forName("686118420").getConstructor(List.class).newInstance(vertices));
        var box = Class.forName("1994198637");
        ((List<Object>)geometry.getField("throws").get(mesh)).add(box.getConstructor(double.class,double.class,double.class,double.class,double.class,double.class)
                .newInstance(8d,4d,-2d,9d,5d,-1d));
        byte[] data = (byte[])encode.invoke(null, mesh, pivot);
        Object restored = geometry.getConstructor().newInstance();
        geometry.getMethod("assert", DataInput.class).invoke(restored, new DataInputStream(new ByteArrayInputStream(data)));
        check(((List<?>)geometry.getField("enum").get(restored)).size()==1);
        var points = (List<?>)geometry.getField("continue").get(restored);
        check(points.size()==3);
        var position = Class.forName("1244167323").getMethod("native");
        var x = vector.getDeclaringClass().getField("assert");
        check(Math.abs(x.getFloat(position.invoke(points.get(0)))-1f)<0.001f);
        check(x.getFloat(position.invoke(vertices.get(0)))==9f);
        var boxes = (List<?>)geometry.getField("throws").get(restored);
        check(boxes.size()==1 && Math.abs(box.getField("return").getDouble(boxes.get(0)))<0.001);
        Class.forName("1441293308", false, geometry.getClassLoader()).getDeclaredMethods();
    }

    private static void testKnife() throws Exception {
        var knife = Class.forName("sz.compat.ModellerKnife");
        var positions = knife.getDeclaredMethod("positions",float.class,boolean.class,int.class);
        positions.setAccessible(true);
        var single = (float[]) positions.invoke(null,.31f,false,511);
        check(single.length==1 && single[0]==.31f);
        var maximum = (float[]) positions.invoke(null,.3f,true,512);
        check(maximum.length==511 && maximum[0]==1f/512 && maximum[510]==511f/512);
        var cuts = (float[]) positions.invoke(null,.1f,true,3);
        check(java.util.Arrays.equals(cuts,new float[]{.25f,.5f,.75f}));
        var geometry = Class.forName("1126738422");
        var mesh = geometry.getConstructor().newInstance();
        var opsType = Class.forName("681159324");
        var ops = opsType.getConstructor(geometry).newInstance(mesh);
        var vector = Class.forName("1987590071").getConstructor(float.class,float.class,float.class);
        var vt = Class.forName("239386075");
        var vertex = Class.forName("1244167323").getConstructor(vt,vt);
        var vertices = new java.util.ArrayList<Object>();
        for (int z : List.of(0,4))
            for (float[] point : List.of(new float[]{0,0},new float[]{4,0},new float[]{4,4},new float[]{0,4}))
                vertices.add(vertex.newInstance(vector.newInstance(point[0],point[1],(float)z),vector.newInstance(0f,0f,1f)));
        ((List)geometry.getField("continue").get(mesh)).addAll(vertices);
        for (int[] face : List.of(new int[]{3,2,1,0},new int[]{4,5,6,7},new int[]{0,1,5,4},
                new int[]{1,2,6,5},new int[]{2,3,7,6},new int[]{3,0,4,7})) {
            Object polygon = opsType.getMethod("while",List.class).invoke(ops,java.util.Arrays.stream(face).mapToObj(vertices::get).toList());
            var uvs = (List)polygon.getClass().getField("double").get(polygon);
            for (float[] uv : List.of(new float[]{0,0},new float[]{1,0},new float[]{1,1},new float[]{0,1}))
                uvs.add(Class.forName("921590923").getConstructor(float.class,float.class).newInstance(uv[0],uv[1]));
        }
        var edges = (List<?>)geometry.getField("switch").get(mesh);
        Object edge = edges.get(0);
        var finder = opsType.getField("default").get(ops);
        var ringMethod = knife.getDeclaredMethod("ring",Object.class,Object.class);
        ringMethod.setAccessible(true);
        var ring = (java.util.Collection<?>)ringMethod.invoke(null,finder,edge);
        if (ring.size()!=4) throw new AssertionError("Ring size "+ring.size());
        var cut = knife.getDeclaredMethod("cut",Object.class,Object.class,Object.class,java.util.Collection.class,float[].class);
        cut.setAccessible(true);
        var result = (List<?>)cut.invoke(null,ops,mesh,edge,ring,cuts);
        int faces = ((List<?>)geometry.getField("enum").get(mesh)).size();
        if (result.size()!=12 || faces!=18) throw new AssertionError("Knife cut "+result.size()+" edges, "+faces+" faces");
    }

    private static void testModellerObj() throws Exception {
        var panelType = Class.forName("1441293308");
        var panel = panelType.getConstructor(Class.forName("352457865")).newInstance(new Object[]{null});
        var meshType = Class.forName("1126738422");
        var opsType = Class.forName("681159324");
        var operations = opsType.getConstructor(meshType);
        var read = panelType.getMethod("import", opsType, Class.forName("239386075"), String.class);
        var write = panelType.getMethod("abstract", opsType, String.class, boolean.class);
        var offset = Class.forName("1987590071").getConstructor().newInstance();
        var directory = java.nio.file.Files.createTempDirectory("modeller-obj-");
        var input = directory.resolve("triangle.obj");
        var output = directory.resolve("saved.obj");
        var second = directory.resolve("roundtrip.obj");
        try {
            java.nio.file.Files.writeString(input, """
                    v 0 0 0
                    v 2 0 0
                    v 0 3 0
                    vt 0 0
                    vt 1 0
                    vt 0 1
                    vn 0 0 1
                    f 1/1/1 2/2/1 3/3/1
                    """);
            var firstMesh = operations.newInstance(meshType.getConstructor().newInstance());
            read.invoke(panel, firstMesh, offset, input.toString());
            write.invoke(panel, firstMesh, output.toString(), true);
            var contents = java.nio.file.Files.readAllLines(output);
            check(contents.contains("v 2.000000 0.000000 0.000000"));
            check(contents.contains("vt 0.000000 1.000000"));
            check(contents.contains("vn 0.000000 0.000000 1.000000"));
            check(contents.contains("f 1/1/1 2/2/2 3/3/3"));
            var nextMesh = operations.newInstance(meshType.getConstructor().newInstance());
            read.invoke(panel, nextMesh, offset, output.toString());
            write.invoke(panel, nextMesh, second.toString(), true);
            check(java.nio.file.Files.mismatch(output, second) == -1);
        } finally {
            for (var file : List.of(second, output, input, directory)) java.nio.file.Files.deleteIfExists(file);
        }
    }

    private static void testSceneBehavior() throws Exception {
        var read = Class.forName("sz.compat.SceneLibrary").getDeclaredMethod("readBehavior", Object.class, byte[].class);
        read.setAccessible(true);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(3); out.writeUTF("cooldown_tick"); out.writeInt(93);
            out.writeByte(0);
        }
        byte[] payload = bytes.toByteArray();
        Object tag = read.invoke(null, null, payload);
        var serialized = new ByteArrayOutputStream();
        Class.forName("724465038").getMethod("native", String.class, Class.forName("724465038"), DataOutput.class)
                .invoke(null, "", tag, new DataOutputStream(serialized));
        check(java.util.Arrays.equals(payload, serialized.toByteArray()));
        for (byte[] invalid : List.of(new byte[0], java.util.Arrays.copyOf(payload, payload.length + 1))) {
            try { read.invoke(null, null, invalid); throw new AssertionError("Invalid scene reply accepted"); }
            catch (java.lang.reflect.InvocationTargetException expected) { check(expected.getCause() instanceof IOException); }
        }
    }

    private static void testFontAtlas() throws Exception {
        byte[] image = java.util.Base64.getDecoder().decode("iU1JQw0KGgoAAAANSUhEUgAAAAIAAAABCAQAAABeK7cBAAAADUlEQVR4nGMQVDxxDwADGgHZhsiyJAAAAABJRU5ErkJggg==");
        var type = Class.forName("417961209");
        var formats = Class.forName("138230717");
        for (String format : List.of("LUMINANCE_ALPHA", "RGBA", "BGRA", "RGB", "LUMINANCE", "ALPHA")) {
            var decoder = type.getConstructor(InputStream.class).newInstance(new ByteArrayInputStream(image));
            var buffer = java.nio.ByteBuffer.allocate(8);
            type.getMethod("void", java.nio.ByteBuffer.class, formats).invoke(decoder, buffer, formats.getField(format).get(null));
            byte[] expected = switch(format) {
                case "LUMINANCE_ALPHA" -> new byte[]{17,33,-56,-34};
                case "ALPHA" -> new byte[]{33,-34};
                case "LUMINANCE" -> new byte[]{17,-56};
                case "RGB" -> new byte[]{17,17,17,-56,-56,-56};
                default -> new byte[]{17,17,17,33,-56,-56,-56,-34};
            };
            check(java.util.Arrays.equals(expected, java.util.Arrays.copyOf(buffer.array(), buffer.position())));
        }
    }

    private static void testUpgradeAudio() throws Exception {
        JsonObject config = new JsonObject();
        for (String category : List.of("armor", "weapon")) {
            JsonObject row = new JsonObject();
            config.add(category, row);
            for (String event : List.of("restore_process", "repair_process")) {
                row.addProperty(event, category + "." + event);
                check((category + "." + event).equals(sz.compat.UpgradeAudio.path(config, category, event)));
            }
            for (boolean success : List.of(false, true)) {
                for (boolean skipped : List.of(false, true)) {
                    String key = (success ? "upgrade_success" : "upgrade_fail") + (skipped ? "_animation_skipped" : "");
                    String cue = category + "." + key;
                    row.addProperty(key, cue);
                    check(cue.equals(sz.compat.UpgradeAudio.path(config, category, success, skipped)));
                }
            }
        }
        check(sz.compat.UpgradeAudio.path(config, "unknown", true, false) == null);
        check("legacy".equals(sz.compat.UpgradeAudio.result(null, true, true, "legacy")));
        var support = new sz.compat.UpgradeAudio.SupportSlot();
        check(!support.placed(15));
        check(!support.placed(15));
        check(support.placed(20));
        check(!support.placed(-1));
        check(support.placed(20));
        config.addProperty("repair_process_all_equipped", "all");
        check("all".equals(sz.compat.UpgradeAudio.path(config, null, "repair_process_all_equipped")));
        for (String screen : List.of("1034210440", "1996692418", "1445426193"))
            Class.forName(screen, false, DecemberResourceTests.class.getClassLoader()).getDeclaredMethods();
    }

    private static void testDds() throws Exception {
        Class<?> stream = Class.forName("1239401881");
        var constructor = Class.forName("1277346351").getConstructor(stream);
        for (String code : List.of("DX10", "DXT1", "BC4S", "BC5S")) {
            int offset = code.equals("DX10") ? 148 : 128;
            var bytes = java.nio.ByteBuffer.allocate(offset + 16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            bytes.putInt(0, 0x20534444).putInt(4, 124).putInt(8, 0x1007);
            bytes.putInt(12, 4).putInt(16, 4).putInt(76, 32).putInt(80, 4);
            bytes.position(84).put(code.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            bytes.putInt(108, 0x1000);
            if (offset == 148) bytes.putInt(128, 98).putInt(132, 3).putInt(136, 4).putInt(140, 1);
            bytes.put(offset, (byte) 123);
            var input = new ByteArrayInputStream(bytes.array());
            var header = constructor.newInstance(stream.getConstructor(InputStream.class).newInstance(input));
            String expected = switch (code) {
                case "DX10" -> "BC7";
                case "BC4S" -> "DXN_X_SIGNED";
                case "BC5S" -> "DXN_XY_SIGNED";
                default -> "DXT1";
            };
            check(((Enum<?>)header.getClass().getField("else").get(header)).name().equals(expected));
            check(header.getClass().getMethod("enum").invoke(header).equals(offset == 148));
            check(input.read() == 123 && bytes.get(sz.compat.DdsHeader.payloadOffset(bytes)) == 123);
            if (offset == 148) {
                for (int field : new int[]{128, 132, 140}) {
                    int saved = bytes.getInt(field);
                    bytes.putInt(field, 777);
                    try {
                        constructor.newInstance(stream.getConstructor(InputStream.class).newInstance(new ByteArrayInputStream(bytes.array())));
                        throw new AssertionError("Invalid DDS header accepted at " + field);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        check(failure.getCause() instanceof IOException);
                    }
                    bytes.putInt(field, saved);
                }
            }
        }
        for (String loader : List.of("347905427", "915639831")) Class.forName(loader, false, stream.getClassLoader()).getDeclaredMethods();
    }
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
