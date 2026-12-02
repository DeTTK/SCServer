package szserver.util;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** Read-only logical resource roots backed by original XEON archives and explicit Git overrides. */
public final class GameResources {
    private static final class Sources {
        final XeonArchive bundled;
        XeonArchive installed;
        Sources(Path path) throws IOException { bundled = new XeonArchive(path); }
    }
    private record Mount(Path root, Sources sources, Path overrides){}
    private static final Map<Path,Mount> ROOTS=new LinkedHashMap<>();
    private static void register(Path root,Sources sources,Path overrides)throws IOException {
        root=root.toAbsolutePath().normalize();
        if(ROOTS.size()>=8&&!ROOTS.containsKey(root))throw new IOException("resource_root_limit");
        ROOTS.put(root,new Mount(root,sources,overrides));
    }
    public static synchronized void mount(Path root,Path archive,Path overrides)throws IOException {
        register(root,new Sources(archive),overrides==null?null:overrides.toAbsolutePath().normalize());
    }
    public static synchronized void alias(Path root,Path alias)throws IOException {
        Mount mount=ROOTS.get(root.toAbsolutePath().normalize());
        if(mount==null)throw new IOException("resource_root_not_mounted:"+root);
        register(alias,mount.sources,mount.overrides);
    }
    private static synchronized Mount find(Path path){Path full=path.toAbsolutePath().normalize();return ROOTS.values().stream().filter(m->full.startsWith(m.root)).max(Comparator.comparingInt(m->m.root.getNameCount())).orElse(null);}
    static Object mountKey(Path path){Mount mount=find(path);return mount==null?null:mount.sources;}
    public static synchronized void mountInstalled(Path root,Path file)throws IOException {
        Mount mount=find(root);
        if(mount==null)throw new IOException("installed_archive_root_not_mounted:"+root);
        mount.sources.installed=new XeonArchive(file);
    }
    static synchronized XeonArchive installed(Path path){Mount mount=find(path);return mount==null?null:mount.sources.installed;}
    private static synchronized XeonArchive source(Mount mount,String key){
        XeonArchive installed=mount.sources.installed;
        return installed!=null && installed.contains(key)?installed:mount.sources.bundled;
    }
    static String bundledItemRow(Path path)throws IOException {
        Mount mount=find(path);
        String name=key(mount,path);
        Path authored=override(mount,name);
        byte[] bytes=authored==null?mount.sources.bundled.read(name):Files.readAllBytes(authored);
        return new String(bytes,StandardCharsets.UTF_8);
    }
    public static boolean mounted(Path path){return find(path)!=null;}
    private static String key(Mount m,Path path)throws IOException{return XeonArchive.safe(m.root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\','/'));}
    private static Path override(Mount m,String name)throws IOException {
        if(m.overrides==null)return null;Path p=m.overrides.resolve(name).normalize();if(!p.startsWith(m.overrides))throw new IOException("resource_override_path");
        if(!Files.isRegularFile(p))return null;if(!p.toRealPath().startsWith(m.overrides.toRealPath()))throw new IOException("resource_override_link");return p;
    }
    public static byte[] read(Path path)throws IOException{Mount m=find(path);if(m==null)return Files.readAllBytes(path);String key=key(m,path);Path p=override(m,key);return p==null?source(m,key).read(key):Files.readAllBytes(p);}
    static byte[] beforeOverride(Path path) throws IOException {
        Mount m = find(path);
        String name = key(m, path);
        return override(m, name) != null && m.sources.bundled.contains(name) ? m.sources.bundled.read(name) : null;
    }
    public static String readString(Path path)throws IOException{return new String(read(path),StandardCharsets.UTF_8);}
    public static long size(Path path)throws IOException{Mount m=find(path);if(m==null)return Files.size(path);String key=key(m,path);Path p=override(m,key);return p==null?source(m,key).size(key):Files.size(p);}
    public static InputStream stream(Path path)throws IOException{return mounted(path)?new ByteArrayInputStream(read(path)):Files.newInputStream(path);}
    public static boolean isFile(Path path){try{Mount m=find(path);return m==null?Files.isRegularFile(path):source(m,key(m,path)).contains(key(m,path))||override(m,key(m,path))!=null;}catch(IOException e){return false;}}
    public static boolean exists(Path path){Mount m=find(path);if(m==null)return Files.exists(path);Path full=path.toAbsolutePath().normalize();if(full.equals(m.root))return true;if(isFile(path))return true;String prefix=m.root.relativize(full).toString().replace('\\','/')+"/";return names(m).anyMatch(n->n.startsWith(prefix));}
    public static Path real(Path path)throws IOException{if(!mounted(path))return path.toRealPath();if(!exists(path))throw new NoSuchFileException(path.toString());return path.toAbsolutePath().normalize();}
    private static synchronized Stream<String> names(Mount m){
        var extra=m.sources.installed;
        return extra==null?m.sources.bundled.names().stream():Stream.concat(m.sources.bundled.names().stream(),extra.names().stream()).distinct();
    }
    public static Stream<Path> walk(Path path)throws IOException {return walk(path,true);}
    static Stream<Path> walk(Path path,boolean includeFallback)throws IOException {
        Mount m=find(path);if(m==null)return Files.walk(path);Set<Path> files=new LinkedHashSet<>();Path full=path.toAbsolutePath().normalize();
        (includeFallback?names(m):m.sources.bundled.names().stream()).map(m.root::resolve).filter(p->p.startsWith(full)).forEach(files::add);
        if(m.overrides!=null&&Files.isDirectory(m.overrides))try(var paths=Files.walk(m.overrides)){for(Path p:paths.filter(Files::isRegularFile).toList()){Path target=m.root.resolve(m.overrides.relativize(p));if(target.startsWith(full))files.add(target);}}
        return files.stream();
    }
    public static URL url(Path root)throws IOException {
        if(!mounted(root))return root.toRealPath().toUri().toURL();Path logical=real(root);
        String prefix="/"+Base64.getUrlEncoder().withoutPadding().encodeToString(logical.toString().getBytes(StandardCharsets.UTF_8))+"/";
        return new URL(null,"xeon://resources"+prefix,new URLStreamHandler(){protected URLConnection openConnection(URL url){return new URLConnection(url){
            public void connect(){}
            private Path entry()throws IOException {String name;try{name=url.toURI().getPath();}catch(URISyntaxException e){throw new IOException("resource_url",e);}if(!name.startsWith(prefix))throw new IOException("resource_url_root");return logical.resolve(XeonArchive.safe(name.substring(prefix.length())));}
            public InputStream getInputStream()throws IOException{return stream(entry());}
            public long getContentLengthLong(){try{return size(entry());}catch(IOException e){return -1;}}
        };}});
    }
    static synchronized void clear(){ROOTS.clear();}
    private GameResources(){}
}
