package com.harry.gambit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Pgn {
    public static class Game {
        public Map<String,String> headers=new LinkedHashMap<String,String>();
        public List<Move> moves=new ArrayList<Move>();
        public List<String> sans=new ArrayList<String>();
        public List<Board> positions=new ArrayList<Board>(); // start + after each move
        public Board start;
        public String result="*";
        public String title(){
            String w=headers.get("White"), b=headers.get("Black");
            if(w!=null||b!=null) return (w==null?"White":w)+" vs "+(b==null?"Black":b);
            String e=headers.get("Event"); return e!=null?e:"Imported game";
        }
    }
    public static class PgnException extends Exception { public PgnException(String m){super(m);} }

    public static Game parse(String text) throws PgnException {
        if(text==null||text.trim().isEmpty()) throw new PgnException("PGN is empty. Paste a game or load the sample.");
        Game g=new Game();
        Matcher hm=Pattern.compile("\\[(\\w+)\\s+\"([^\"]*)\"\\]").matcher(text);
        while(hm.find()) g.headers.put(hm.group(1),hm.group(2));
        String body=text.replaceAll("\\[\\w+\\s+\"[^\"]*\"\\]","");
        // strip comments, variations, NAGs
        body=body.replaceAll("\\{[^}]*\\}"," ");
        body=body.replaceAll("(?m);.*$"," ");
        StringBuilder clean=new StringBuilder(); int depth=0;
        for(int i=0;i<body.length();i++){ char c=body.charAt(i);
            if(c=='(') depth++;
            else if(c==')'){ if(depth>0) depth--; }
            else if(depth==0) clean.append(c);
        }
        body=clean.toString().replaceAll("\\$\\d+"," ");
        body=body.replaceAll("\\d+\\.(\\.\\.)?"," ");
        Board board;
        String fen=g.headers.get("FEN");
        try { board = fen!=null ? Board.fromFen(fen) : Board.start(); }
        catch(Exception e){ throw new PgnException("Bad FEN header: "+e.getMessage()); }
        g.start=board.copy(); g.positions.add(board.copy());
        String[] tokens=body.trim().split("\\s+");
        int ply=0;
        for(String tok:tokens){
            if(tok.isEmpty()) continue;
            if(tok.equals("1-0")||tok.equals("0-1")||tok.equals("1/2-1/2")||tok.equals("*")){
                g.result=tok; continue;
            }
            String sanTok=tok.replaceAll("[!?]+$","");
            Move m=board.parseSan(sanTok);
            if(m==null){
                int moveNo=ply/2+1; String side=(ply%2==0)?"White":"Black";
                throw new PgnException("Invalid move at move "+moveNo+" ("+side+"): \""+tok
                    +"\" is not legal in this position. Check the PGN around there.");
            }
            g.sans.add(board.san(m)); g.moves.add(m);
            board=board.apply(m); g.positions.add(board.copy()); ply++;
        }
        if(g.moves.isEmpty()) throw new PgnException("No moves found in that PGN. Example: 1. e4 e5 2. Nf3 Nc6");
        String res=g.headers.get("Result");
        if(res!=null&&(g.result.equals("*"))) g.result=res;
        return g;
    }
    public static String export(String white,String black,String result,Board start,
                                List<String> sans,boolean customStart){
        StringBuilder sb=new StringBuilder();
        sb.append("[Event \"Gambit game\"]\n");
        sb.append("[Site \"Gambit app\"]\n");
        sb.append("[White \"").append(white).append("\"]\n");
        sb.append("[Black \"").append(black).append("\"]\n");
        sb.append("[Result \"").append(result).append("\"]\n");
        if(customStart&&start!=null){
            sb.append("[SetUp \"1\"]\n[FEN \"").append(start.toFen()).append("\"]\n");
        }
        sb.append("\n");
        boolean whiteFirst = start==null||start.whiteToMove;
        int moveNo = start==null?1:start.fullmove;
        for(int i=0;i<sans.size();i++){
            boolean isWhite = whiteFirst ? i%2==0 : i%2==1;
            if(isWhite) sb.append(moveNo).append(". ");
            else if(i==0) sb.append(moveNo).append("... ");
            sb.append(sans.get(i)).append(' ');
            if(!isWhite) moveNo++;
            if(i%10==9) sb.append("\n");
        }
        sb.append(result).append("\n");
        return sb.toString();
    }
    public static final String SAMPLE =
        "[Event \"Opera Game\"]\n[Site \"Paris\"]\n[Date \"1858\"]\n"
        +"[White \"Paul Morphy\"]\n[Black \"Duke Karl / Count Isouard\"]\n[Result \"1-0\"]\n\n"
        +"1. e4 e5 2. Nf3 d6 3. d4 Bg4 4. dxe5 Bxf3 5. Qxf3 dxe5 6. Bc4 Nf6 "
        +"7. Qb3 Qe7 8. Nc3 c6 9. Bg5 b5 10. Nxb5 cxb5 11. Bxb5+ Nbd7 "
        +"12. O-O-O Rd8 13. Rxd7 Rxd7 14. Rd1 Qe6 15. Bxd7+ Nxd7 "
        +"16. Qb8+ Nxb8 17. Rd8# 1-0\n";
    public static final String SAMPLE2 =
        "[Event \"Scholar's mate example\"]\n[White \"White\"]\n[Black \"Black\"]\n[Result \"1-0\"]\n\n"
        +"1. e4 e5 2. Bc4 Nc6 3. Qh5 Nf6?? 4. Qxf7# 1-0\n";
}
