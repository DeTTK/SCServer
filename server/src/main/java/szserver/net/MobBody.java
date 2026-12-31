package szserver.net;

import java.util.*;

/** Hit zones of the mutants: the boxes of gloomycore/colliders/<mutant>, standing, in centimetres, zones by part name as the client does it (the boar has no part called head). */
final class MobBody {
    private MobBody(){}
    /** zone back front bottom top left right */
    private static final Map<String,List<PlayerBody.Part>> PARTS=Map.of(
        "dog",parts("1 -57 -47 51 65 -5 6,3 18 33 -2 6 5 16,3 13 25 13 42 7 15,3 11 34 40 59 5 17,3 17 36 55 79 6 17,3 19 33 -2 6 -16 -5,3 13 25 13 42 -15 -7,3 11 34 40 61 -17 -5,3 16 36 52 81 -17 -6,2 23 70 79 101 -10 10,2 17 43 68 88 -13 12,1 3 38 45 84 -15 15,1 -6 15 44 79 -14 14,1 -27 -7 46 77 -13 13,1 -50 -22 45 77 -11 13,1 -49 -39 3 17 6 13,3 -52 -31 17 38 5 14,3 -49 -24 36 64 0 15,3 -52 -31 17 41 -14 -4,3 -49 -24 38 64 -15 -1"),
        "boar",parts("1 -99 -80 14 40 -22 -10,1 -88 -67 0 18 -25 -11,1 -92 -48 43 99 -25 25,1 -55 -12 25 111 -36 36,1 -12 32 27 119 -40 40,1 27 34 87 116 -36 36,1 30 41 39 83 -28 28,1 35 110 37 114 -29 29,1 -90 -52 36 72 5 28,1 -100 -76 35 49 9 23,1 4 33 34 52 -38 -14,1 7 34 10 35 -34 -15,1 23 44 0 14 -27 -13,1 4 33 34 52 14 38,1 7 34 10 35 15 34,1 23 44 0 14 13 27,1 -99 -80 14 40 10 22,1 -88 -67 0 18 11 25,1 -90 -52 36 72 -28 -5,1 -100 -76 35 49 -23 -9"),
        "flesh",parts("3 42 60 13 65 8 34,3 18 55 53 78 8 39,3 7 33 64 116 20 52,3 -3 38 88 130 27 46,3 39 61 10 64 -48 -12,3 19 56 50 79 -37 -13,3 7 33 64 116 -53 -19,3 -3 38 88 130 -46 -27,2 27 63 62 154 -21 24,2 31 37 69 147 -25 25,1 -20 37 62 156 -33 33,1 -76 17 64 149 -33 33,1 -72 -16 -2 62 9 36,3 -66 -20 41 75 18 39,3 -48 -10 59 109 11 48,1 -76 -16 -2 66 -45 -20,3 -68 -24 43 74 -46 -21,3 -48 -14 61 106 -47 -15,3 43 60 0 20 -50 -32,3 47 62 0 20 21 38"),
        // The file has its arms spread, in the game they hang down.
        "krovosos",parts("1 -37 5 93 162 -21 21,3 -31 0 75 164 -52 -21,3 -31 0 75 164 21 52,3 -25 11 -3 93 -30 -1,3 -25 11 -3 93 1 30,2 -24 20 161 193 -13 13"),
        // The file has him upright, in the game he goes on all fours: own estimate.
        "snork",parts("2 30 80 50 95 -22 22,1 -60 32 35 95 -28 28,3 5 45 0 55 -45 -18,3 5 45 0 55 18 45,3 -80 -30 0 50 -45 -10,3 -80 -30 0 50 10 45"),
        "tushkan",parts("1 -31 1 29 70 -17 17,1 5 26 21 52 -17 17,3 5 29 0 15 -14 -3,1 -27 -8 11 52 9 20,1 -37 -23 12 33 -20 -10,1 -42 -25 24 63 -6 6,2 22 39 21 45 -12 12,3 5 25 15 39 3 14,1 -37 -23 12 33 10 20,1 -39 -18 0 32 -20 -9,1 -52 -38 16 29 -2 2,2 39 62 23 46 -11 10,3 5 29 0 15 3 14,1 -39 -18 0 32 9 20,1 -10 18 23 65 -17 17,3 5 25 15 39 -14 -3,1 -27 -8 11 52 -20 -9"));
    private static List<PlayerBody.Part> parts(String text){
        var out=new ArrayList<PlayerBody.Part>();
        for(String box:text.split(",")){var v=box.split(" ");double[] n=new double[7];for(int i=0;i<7;i++)n[i]=Integer.parseInt(v[i])/100d;out.add(PlayerBody.part(Integer.parseInt(v[0]),n[1],n[2],n[3],n[4],n[5],n[6]));}
        return List.copyOf(out);
    }
    static PlayerBody.Hit hit(String species,double[] origin,double[] direction,double[] feet,float yaw,double grow,double max){return PlayerBody.trace(PARTS.getOrDefault(species,PARTS.get("dog")),origin,direction,feet,yaw,1,grow,max);}
}
