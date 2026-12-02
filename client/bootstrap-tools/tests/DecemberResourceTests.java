import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.util.List;
import sz.compat.HandbookPreview;
import sz.compat.NbtListSize;
import sz.compat.TracerVisibility;

public final class DecemberResourceTests {
    public static void main(String[] args) throws Exception {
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
    private static void check(boolean value){if(!value)throw new AssertionError();}
}
