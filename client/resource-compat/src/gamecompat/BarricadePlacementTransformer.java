package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** The local tournament deployable preview uses the same physical checks as a regular deployable. */
public final class BarricadePlacementTransformer implements ClassFileTransformer, Opcodes {
    private static final String BARRICADE="1614412101", CAMP="1501494000", HALT="1514559278";
    private static final String BASE="1792292307";
    private static final String SIGNATURE="(L200241649;L1500514786;FFFI)L595713561;";

    @Override public byte[] transform(ClassLoader loader,String name,Class<?> type,ProtectionDomain domain,byte[] original){
        if(!BARRICADE.equals(name) && !CAMP.equals(name) && !HALT.equals(name))return null;
        var node=new ClassNode();
        new ClassReader(original).accept(node,0);
        for(var method:node.methods){
            if(!method.name.equals("strictfp")||!method.desc.equals(SIGNATURE))continue;
            boolean nativeCheck=false;
            for(var instruction:method.instructions)
                if(instruction instanceof MethodInsnNode call&&call.getOpcode()==INVOKESPECIAL&&call.owner.equals(BASE)
                    &&call.name.equals(method.name)&&call.desc.equals(SIGNATURE))nativeCheck=true;
            if(!nativeCheck)return null;
            method.instructions.clear();
            method.tryCatchBlocks.clear();
            if(method.localVariables!=null)method.localVariables.clear();
            for(int i=0;i<=6;i++)method.instructions.add(new VarInsnNode(i<3?ALOAD:i<6?FLOAD:ILOAD,i));
            method.instructions.add(new MethodInsnNode(INVOKESPECIAL,BASE,method.name,SIGNATURE,false));
            method.instructions.add(new InsnNode(ARETURN));
            var output=new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(output);
            return output.toByteArray();
        }
        return null;
    }
}
