import java.nio.file.*;
import java.util.jar.*;
import java.net.*;
import java.lang.reflect.Array;
import org.objectweb.asm.*;

public final class ChunkObjectGuardTest implements Opcodes {
    static final String[] types={"1886271463","447252483","1987590071","1199554295","463107829","1596173232"};
    static byte[] fixture(String name) {
        ClassWriter w=new ClassWriter(ClassWriter.COMPUTE_MAXS);
        w.visit(V17,ACC_PUBLIC,name,null,"java/lang/Object",null);
        var init=w.visitMethod(ACC_PUBLIC,"<init>","()V",null,null);
        init.visitCode();init.visitVarInsn(ALOAD,0);init.visitMethodInsn(INVOKESPECIAL,"java/lang/Object","<init>","()V",false);
        init.visitInsn(RETURN);init.visitMaxs(0,0);init.visitEnd();
        if(name.equals(types[0])) w.visitField(ACC_PUBLIC,"class","L1814125595;",null,null).visitEnd();
        if(name.equals("1814125595")) w.visitField(ACC_PUBLIC,"e","[L1596173232;",null,null).visitEnd();
        if(name.equals("1129534474")){
            String desc="(L"+String.join(";L",types)+";I)I";
            var m=w.visitMethod(ACC_PUBLIC,"char",desc,null,null);m.visitCode();
            m.visitIntInsn(BIPUSH,17);m.visitInsn(IRETURN);m.visitMaxs(0,0);m.visitEnd();
        }
        w.visitEnd();return w.toByteArray();
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("chunk-guard-test"), jar=root.resolve("fixture.jar");
        try(var out=new JarOutputStream(Files.newOutputStream(jar))){
            for(String n:("1129534474 1814125595 "+String.join(" ",types)).split(" ")){
                out.putNextEntry(new JarEntry(n+".class"));out.write(fixture(n));out.closeEntry();
            }
        }
        InstallChunkObjectGuard.main(new String[]{root.toString(),jar.toString()});
        try(var loader=new URLClassLoader(new URL[]{root.toUri().toURL(),jar.toUri().toURL()},null)){
            var renderer=loader.loadClass("1129534474").getConstructor().newInstance();
            var obj=loader.loadClass(types[0]).getConstructor().newInstance();
            var def=loader.loadClass("1814125595").getConstructor().newInstance();
            obj.getClass().getField("class").set(obj,def);
            var variants=def.getClass().getField("e");var type=loader.loadClass(types[5]);
            var draw=renderer.getClass().getDeclaredMethods()[0];
            for(int length:new int[]{-1,0,1})for(boolean explicit:new boolean[]{false,true}){
                variants.set(def,length<0?null:Array.newInstance(type,length));
                Object result=draw.invoke(renderer,obj,null,null,null,null,explicit?type.getConstructor().newInstance():null,0);
                if(!result.equals(explicit||length>0?17:0))throw new AssertionError();
            }
        }
        System.out.println("PASS missing, empty, populated variants with and without explicit override");
    }
}
