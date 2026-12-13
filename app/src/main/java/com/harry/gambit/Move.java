package com.harry.gambit;

public class Move {
    public final int from, to, promo; // promo = abs piece type (2..5) or 0
    public final boolean castleK, castleQ, enPassant, doublePush;
    public Move(int from, int to, int promo) { this(from,to,promo,false,false,false,false); }
    public Move(int from, int to, int promo, boolean ck, boolean cq, boolean ep, boolean dp) {
        this.from=from; this.to=to; this.promo=promo; castleK=ck; castleQ=cq; enPassant=ep; doublePush=dp;
    }
    public String uci() {
        String s = Board.squareName(from)+Board.squareName(to);
        if (promo!=0) s += "nbrq".charAt(promo-2);
        return s;
    }
    public boolean equalsMove(Move o){ return o!=null && from==o.from && to==o.to && promo==o.promo; }
}
