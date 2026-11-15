package main;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Random;

import other.move.Move;
import other.state.State;
import search.mcts.finalmoveselection.FinalMoveSelectionStrategy;
import search.mcts.nodes.BaseNode;

public class BetaStochasticSelection implements FinalMoveSelectionStrategy {
	
    private float alpha = 0.5f;
    private float beta = 0.5f;
    private boolean minMaxNormalize = false;

    public static final float MAX = 1;
    public static final float MIN = -MAX;
    public static final float NEUTRAL = (MIN + MAX)/2;
    
    public BetaStochasticSelection(float alpha, float beta) {
        this.alpha = alpha;
        this.beta = beta;
        this.minMaxNormalize = false;
    }

    public BetaStochasticSelection(float alpha, float beta, boolean minMaxNormalize) {
        this.alpha = alpha;
        this.beta = beta;
        this.minMaxNormalize = minMaxNormalize;
    }

    @Override
    public Move selectMove(BaseNode rootNode) {
        State rootState = rootNode.contextRef().state();
        int moverAgent = rootState.playerToAgent(rootState.mover());
        int numChildren = rootNode.numLegalMoves();

        HashMap<Move, Float> ratedMoves = new HashMap<>();
        for(int i = 0; i < numChildren; ++i) {
            BaseNode child = rootNode.childForNthLegalMove(i);
            //int numVisits = child == null ? 0 : child.numVisits();
            double score = child == null ? 0.0 : child.expectedScore(moverAgent);
            Move move = rootNode.nthLegalMove(i);
            ratedMoves.put(move, normalizeTo0To1((float)score));
        }

        return selectMoveByScore(ratedMoves);
    }

    private Move selectMoveByScore(HashMap<Move, Float> ratedMoves) {
        // HashMap iteration order decides ties, as it always has.
        ArrayList<Move> moves = new ArrayList<>(ratedMoves.keySet());
        float[] qualities = new float[moves.size()];
        for(int i = 0; i < qualities.length; ++i) {
            qualities[i] = ratedMoves.get(moves.get(i));
        }

        if(this.minMaxNormalize) {
            BetaTargetSelection.minMaxNormalize(qualities);
        }

        int selected = BetaTargetSelection.closestTo(qualities, BetaTargetSelection.sampleTargetQuality(alpha, beta));
        return selected < 0 ? null : moves.get(selected);
    }

    private float normalizeTo0To1(float score) {
        return (score - MIN) / (MAX - MIN);
    }
    
    @Override
    public void customise(String[] arg0) { 

    }

    public float getAlpha() {
        return alpha;
    }

    public float getBeta() {
        return beta;
    }
}
