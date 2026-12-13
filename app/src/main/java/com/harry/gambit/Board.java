package com.harry.gambit;
import java.util.ArrayList;
import java.util.List;

/** Square 0=a8 ... 63=h1. Pieces: white +, black -, 1P 2N 3B 4R 5Q 6K. */
public class Board {
    public int[] sq = new int[64];
    public boolean whiteToMove = true;
    public int castling = 15; // 1 WK 2 WQ 4 BK 8 BQ
    public int ep = -1;
    public int halfmove = 0, fullmove = 1;

    public static final int[] VALUE = {0,100,320,330,500,900,20000};
    public static String squareName(int s){ return ""+(char)('a'+(s%8))+(char)('8'-(s/8)); }
    public static int squareFromName(String n){
        if(n==null||n.length()<2) return -1;
        int f=n.charAt(0)-'a', r='8'-n.charAt(1);
        if(f<0||f>7||r<0||r>7) return -1;
        return r*8+f;
    }
    public static Board start(){
        Board b=new Board();
        int[] back={4,2,3,5,6,3,2,4};
        for(int i=0;i<8;i++){ b.sq[i]=-back[i]; b.sq[8+i]=-1; b.sq[48+i]=1; b.sq[56+i]=back[i]; }
        return b;
    }
    public Board copy(){
        Board b=new Board(); System.arraycopy(sq,0,b.sq,0,64);
        b.whiteToMove=whiteToMove; b.castling=castling; b.ep=ep; b.halfmove=halfmove; b.fullmove=fullmove;
        return b;
    }
    public static Board fromFen(String fen) throws IllegalArgumentException {
        if(fen==null) throw new IllegalArgumentException("Empty FEN");
        String[] parts=fen.trim().split("\\s+");
        if(parts.length<2) throw new IllegalArgumentException("FEN needs board and side to move");
        Board b=new Board(); b.castling=0; b.ep=-1;
        String[] rows=parts[0].split("/");
        if(rows.length!=8) throw new IllegalArgumentException("FEN board must have 8 ranks");
        String letters="PNBRQK";
        for(int r=0;r<8;r++){
            int f=0;
            for(int i=0;i<rows[r].length();i++){
                char c=rows[r].charAt(i);
                if(c>='1'&&c<='8'){ f+=c-'0'; }
                else {
                    int t=letters.indexOf(Character.toUpperCase(c))+1;
                    if(t==0||f>7) throw new IllegalArgumentException("Bad FEN piece '"+c+"'");
                    b.sq[r*8+f]=Character.isUpperCase(c)?t:-t; f++;
                }
            }
            if(f!=8) throw new IllegalArgumentException("FEN rank "+(8-r)+" does not add up to 8");
        }
        if(parts[1].equals("w")) b.whiteToMove=true;
        else if(parts[1].equals("b")) b.whiteToMove=false;
        else throw new IllegalArgumentException("FEN side to move must be w or b");
        if(parts.length>2 && !parts[2].equals("-")){
            if(parts[2].contains("K")) b.castling|=1;
            if(parts[2].contains("Q")) b.castling|=2;
            if(parts[2].contains("k")) b.castling|=4;
            if(parts[2].contains("q")) b.castling|=8;
        }
        if(parts.length>3 && !parts[3].equals("-")) b.ep=squareFromName(parts[3]);
        if(parts.length>4) try{ b.halfmove=Integer.parseInt(parts[4]); }catch(Exception e){}
        if(parts.length>5) try{ b.fullmove=Integer.parseInt(parts[5]); }catch(Exception e){}
        if(b.kingSquare(true)<0||b.kingSquare(false)<0) throw new IllegalArgumentException("FEN must contain both kings");
        return b;
    }
    public String toFen(){
        StringBuilder sb=new StringBuilder(); String letters=" PNBRQK";
        for(int r=0;r<8;r++){ int empty=0;
            for(int f=0;f<8;f++){ int p=sq[r*8+f];
                if(p==0) empty++;
                else { if(empty>0){sb.append(empty);empty=0;}
                    char c=letters.charAt(Math.abs(p)); sb.append(p>0?c:Character.toLowerCase(c)); } }
            if(empty>0) sb.append(empty);
            if(r<7) sb.append('/');
        }
        sb.append(whiteToMove?" w ":" b ");
        String c=((castling&1)!=0?"K":"")+((castling&2)!=0?"Q":"")+((castling&4)!=0?"k":"")+((castling&8)!=0?"q":"");
        sb.append(c.isEmpty()?"-":c).append(' ').append(ep>=0?squareName(ep):"-")
          .append(' ').append(halfmove).append(' ').append(fullmove);
        return sb.toString();
    }
    /** Position key for repetition (board+turn+castling+ep). */
    public String positionKey(){
        String f=toFen(); String[] p=f.split(" "); return p[0]+" "+p[1]+" "+p[2]+" "+p[3];
    }
    public int kingSquare(boolean white){
        int k=white?6:-6; for(int i=0;i<64;i++) if(sq[i]==k) return i; return -1;
    }
    public boolean inCheck(boolean white){
        int k=kingSquare(white); return k>=0 && isAttacked(k,!white);
    }
    public boolean isAttacked(int target, boolean byWhite){
        int tf=target%8, tr=target/8;
        // pawns: white pawn sits one rank below target (higher index rank), black above
        int pr = byWhite ? tr+1 : tr-1;
        if(pr>=0&&pr<8){ int pawn=byWhite?1:-1;
            if(tf>0 && sq[pr*8+tf-1]==pawn) return true;
            if(tf<7 && sq[pr*8+tf+1]==pawn) return true; }
        int[][] knight={{1,2},{2,1},{2,-1},{1,-2},{-1,-2},{-2,-1},{-2,1},{-1,2}};
        int n=byWhite?2:-2;
        for(int[] d:knight){ int f=tf+d[0],r=tr+d[1];
            if(f>=0&&f<8&&r>=0&&r<8&&sq[r*8+f]==n) return true; }
        int king=byWhite?6:-6;
        for(int dr=-1;dr<=1;dr++) for(int df=-1;df<=1;df++){
            if(dr==0&&df==0) continue; int f=tf+df,r=tr+dr;
            if(f>=0&&f<8&&r>=0&&r<8&&sq[r*8+f]==king) return true; }
        int[][] straight={{1,0},{-1,0},{0,1},{0,-1}};
        int[][] diag={{1,1},{1,-1},{-1,1},{-1,-1}};
        for(int[] d:straight){ int f=tf,r=tr;
            while(true){ f+=d[0]; r+=d[1]; if(f<0||f>7||r<0||r>7) break;
                int p=sq[r*8+f]; if(p!=0){ if((p>0)==byWhite&&(Math.abs(p)==4||Math.abs(p)==5)) return true; break; } } }
        for(int[] d:diag){ int f=tf,r=tr;
            while(true){ f+=d[0]; r+=d[1]; if(f<0||f>7||r<0||r>7) break;
                int p=sq[r*8+f]; if(p!=0){ if((p>0)==byWhite&&(Math.abs(p)==3||Math.abs(p)==5)) return true; break; } } }
        return false;
    }
    public List<Move> pseudoMoves(){
        List<Move> out=new ArrayList<Move>();
        boolean w=whiteToMove;
        for(int i=0;i<64;i++){ int p=sq[i]; if(p==0||(p>0)!=w) continue;
            int t=Math.abs(p), f=i%8, r=i/8;
            if(t==1){
                int dir=w?-8:8, startRank=w?6:1, promoRank=w?0:7;
                int one=i+dir;
                if(one>=0&&one<64&&sq[one]==0){
                    addPawnMove(out,i,one,promoRank);
                    int two=i+2*dir;
                    if(r==startRank&&sq[two]==0) out.add(new Move(i,two,0,false,false,false,true));
                }
                for(int df=-1;df<=1;df+=2){ int nf=f+df; if(nf<0||nf>7) continue;
                    int to=i+dir+df; if(to<0||to>63) continue;
                    if(sq[to]!=0&&(sq[to]>0)!=w) addPawnMove(out,i,to,promoRank);
                    else if(to==ep) out.add(new Move(i,to,0,false,false,true,false));
                }
            } else if(t==2||t==6){
                int[][] ds = t==2 ? new int[][]{{1,2},{2,1},{2,-1},{1,-2},{-1,-2},{-2,-1},{-2,1},{-1,2}}
                                  : new int[][]{{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
                for(int[] d:ds){ int nf=f+d[0],nr=r+d[1];
                    if(nf<0||nf>7||nr<0||nr>7) continue; int to=nr*8+nf;
                    if(sq[to]==0||(sq[to]>0)!=w) out.add(new Move(i,to,0)); }
                if(t==6) addCastling(out,w);
            } else {
                int[][] ds;
                if(t==3) ds=new int[][]{{1,1},{1,-1},{-1,1},{-1,-1}};
                else if(t==4) ds=new int[][]{{1,0},{-1,0},{0,1},{0,-1}};
                else ds=new int[][]{{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
                for(int[] d:ds){ int nf=f,nr=r;
                    while(true){ nf+=d[0]; nr+=d[1]; if(nf<0||nf>7||nr<0||nr>7) break;
                        int to=nr*8+nf;
                        if(sq[to]==0) out.add(new Move(i,to,0));
                        else { if((sq[to]>0)!=w) out.add(new Move(i,to,0)); break; } } }
            }
        }
        return out;
    }
    private void addPawnMove(List<Move> out,int from,int to,int promoRank){
        if(to/8==promoRank){ for(int pr=5;pr>=2;pr--) out.add(new Move(from,to,pr)); }
        else out.add(new Move(from,to,0));
    }
    private void addCastling(List<Move> out, boolean w){
        if(w && sq[60]==6){
            if((castling&1)!=0 && sq[63]==4 && sq[61]==0 && sq[62]==0
               && !isAttacked(60,false)&&!isAttacked(61,false)&&!isAttacked(62,false))
                out.add(new Move(60,62,0,true,false,false,false));
            if((castling&2)!=0 && sq[56]==4 && sq[59]==0 && sq[58]==0 && sq[57]==0
               && !isAttacked(60,false)&&!isAttacked(59,false)&&!isAttacked(58,false))
                out.add(new Move(60,58,0,false,true,false,false));
        }
        if(!w && sq[4]==-6){
            if((castling&4)!=0 && sq[7]==-4 && sq[5]==0 && sq[6]==0
               && !isAttacked(4,true)&&!isAttacked(5,true)&&!isAttacked(6,true))
                out.add(new Move(4,6,0,true,false,false,false));
            if((castling&8)!=0 && sq[0]==-4 && sq[3]==0 && sq[2]==0 && sq[1]==0
               && !isAttacked(4,true)&&!isAttacked(3,true)&&!isAttacked(2,true))
                out.add(new Move(4,2,0,false,true,false,false));
        }
    }
    public List<Move> legalMoves(){
        List<Move> out=new ArrayList<Move>();
        for(Move m:pseudoMoves()){
            Board b=apply(m);
            if(!b.inCheck(whiteToMove)) out.add(m);
        }
        return out;
    }
    public List<Move> legalMovesFrom(int from){
        List<Move> out=new ArrayList<Move>();
        for(Move m:legalMoves()) if(m.from==from) out.add(m);
        return out;
    }
    public Board apply(Move m){
        Board b=copy(); int p=b.sq[m.from]; boolean w=p>0;
        int captured=b.sq[m.to];
        b.halfmove = (Math.abs(p)==1||captured!=0||m.enPassant)?0:halfmove+1;
        b.sq[m.from]=0;
        if(m.enPassant){ int capSq=m.to+(w?8:-8); b.sq[capSq]=0; }
        b.sq[m.to]= m.promo!=0 ? (w?m.promo:-m.promo) : p;
        if(m.castleK){ if(w){b.sq[61]=4;b.sq[63]=0;} else {b.sq[5]=-4;b.sq[7]=0;} }
        if(m.castleQ){ if(w){b.sq[59]=4;b.sq[56]=0;} else {b.sq[3]=-4;b.sq[0]=0;} }
        if(Math.abs(p)==6) b.castling &= w?~3:~12;
        if(m.from==63||m.to==63) b.castling&=~1;
        if(m.from==56||m.to==56) b.castling&=~2;
        if(m.from==7||m.to==7) b.castling&=~4;
        if(m.from==0||m.to==0) b.castling&=~8;
        b.ep = m.doublePush ? (m.from+m.to)/2 : -1;
        if(!w) b.fullmove=fullmove+1;
        b.whiteToMove=!whiteToMove;
        return b;
    }
    public boolean isCapture(Move m){ return sq[m.to]!=0||m.enPassant; }
    public int capturedType(Move m){ return m.enPassant?1:Math.abs(sq[m.to]); }

    public String san(Move m){ return san(m, legalMoves()); }
    public String san(Move m, List<Move> legal){
        String core;
        if(m.castleK) core="O-O";
        else if(m.castleQ) core="O-O-O";
        else {
            int p=Math.abs(sq[m.from]); boolean cap=isCapture(m);
            StringBuilder sb=new StringBuilder();
            if(p==1){
                if(cap) sb.append((char)('a'+(m.from%8))).append('x');
                sb.append(squareName(m.to));
                if(m.promo!=0) sb.append('=').append("NBRQ".charAt(m.promo-2));
            } else {
                sb.append("PNBRQK".charAt(p-1));
                boolean other=false,sameFile=false,sameRank=false;
                for(Move o:legal){ if(o.from!=m.from&&o.to==m.to&&Math.abs(sq[o.from])==p){
                    other=true; if(o.from%8==m.from%8) sameFile=true; if(o.from/8==m.from/8) sameRank=true; } }
                if(other){
                    if(!sameFile) sb.append((char)('a'+(m.from%8)));
                    else if(!sameRank) sb.append((char)('8'-(m.from/8)));
                    else sb.append(squareName(m.from));
                }
                if(cap) sb.append('x');
                sb.append(squareName(m.to));
            }
            core=sb.toString();
        }
        Board after=apply(m);
        if(after.inCheck(after.whiteToMove))
            core += after.legalMoves().isEmpty() ? "#" : "+";
        return core;
    }
    /** Parse SAN against legal moves; returns null if no/ambiguous match. */
    public Move parseSan(String raw){
        if(raw==null) return null;
        String s=raw.trim().replace("0-0-0","O-O-O").replace("0-0","O-O");
        s=s.replaceAll("[+#?!]+$","");
        List<Move> legal=legalMoves();
        for(Move m:legal){
            String core=san(m,legal).replaceAll("[+#]+$","");
            if(core.equals(s)) return m;
        }
        // Loose fallback: piece + destination + promo, ignore disambiguation/capture mark
        if(s.equals("O-O")||s.equals("O-O-O")){
            for(Move m:legal) if(s.equals("O-O")?m.castleK:m.castleQ) return m;
            return null;
        }
        int promo=0; String body=s;
        int eq=s.indexOf('=');
        if(eq>=0&&eq+1<s.length()){ int t="NBRQ".indexOf(s.charAt(eq+1)); if(t>=0) promo=t+2; body=s.substring(0,eq); }
        if(body.length()<2) return null;
        int dest=squareFromName(body.substring(body.length()-2));
        if(dest<0) return null;
        int piece=1;
        if(body.length()>2 && "NBRQK".indexOf(body.charAt(0))>=0) piece="PNBRQK".indexOf(body.charAt(0))+1;
        Move found=null; int count=0;
        for(Move m:legal){
            if(m.to==dest&&Math.abs(sq[m.from])==piece&&m.promo==promo){ found=m; count++; }
        }
        return count==1?found:null;
    }
    public boolean insufficientMaterial(){
        int minors=0; int bishopColor=-1; boolean bishopsOnly=true;
        for(int i=0;i<64;i++){ int t=Math.abs(sq[i]);
            if(t==1||t==4||t==5) return false;
            if(t==2){ minors++; bishopsOnly=false; }
            if(t==3){ minors++; int c=((i%8)+(i/8))%2;
                if(bishopColor<0) bishopColor=c; else if(bishopColor!=c) bishopsOnly=false; }
        }
        if(minors<=1) return true;
        return bishopsOnly; // only bishops, all on same colour
    }
    /** 0 ongoing, 1 white wins mate, -1 black wins mate, 2 draw */
    public int gameState(){
        if(legalMoves().isEmpty()) return inCheck(whiteToMove) ? (whiteToMove?-1:1) : 2;
        if(insufficientMaterial()||halfmove>=100) return 2;
        return 0;
    }
    public int materialDiff(){ // white minus black, centipawns, no kings
        int s=0; for(int p:sq) if(p!=0&&Math.abs(p)!=6) s+= p>0?VALUE[p]:-VALUE[-p];
        return s;
    }
    public static long perft(Board b,int depth){
        if(depth==0) return 1;
        long nodes=0;
        for(Move m:b.legalMoves()) nodes+=perft(b.apply(m),depth-1);
        return nodes;
    }
}
