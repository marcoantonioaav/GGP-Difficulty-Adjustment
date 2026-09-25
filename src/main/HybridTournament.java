package main;
import java.util.ArrayList;
import java.util.List;

import game.Game;
import metadata.ai.heuristics.Heuristics;
import metadata.ai.heuristics.terms.HeuristicTerm;
import other.AI;
import other.GameLoader;
import other.context.Context;
import other.model.Model;
import other.trial.Trial;
import search.mcts.MCTS;
import search.minimax.AlphaBetaSearch;
import search.mcts.MCTS;
import search.minimax.AlphaBetaSearch;
import supplementary.experiments.EvalGamesSet;

public class HybridTournament {

	private HybridTournament() {}
	
	private static float MyHeuristic()
	{
	    return 0.5f;
	}

	public static void main(final String[] args) {
		
		final boolean USE_GUI = false;
		
		final int MAX_WALL_TIME = -1;
		
		// Go 9x9 (cobertura territorial e finito)
		// Reversi (cobertura territorial e finito)
		
		// Hasami Shogi (cobertura territorial e não finito)
		
		// Dai Hasami Shogi (alinhamento e não finito)
		
		
		
		//List<String> GAME_NAMES = List.of("Go.lud"/*, "Reversi.lud", "Hasami Shogi.lud", "Dai Hasami Shogi.lud"*/);
		//List<String> GAME_NAMES = List.of(/*"Go.lud",*/ "Reversi.lud"/*, "Hasami Shogi.lud", "Dai Hasami Shogi.lud"*/);
		//List<String> GAME_NAMES = List.of(/*"Go.lud", "Reversi.lud",*/ "Hasami Shogi.lud"/*, "Dai Hasami Shogi.lud"*/);
		//List<String> GAME_NAMES = List.of(/*"Go.lud", "Reversi.lud", "Hasami Shogi.lud",*/ "Dai Hasami Shogi.lud");
		
		List<String> GAME_NAMES = List.of(/*"Yavalath.lud",*/"American Pool Checkers.lud");
		int GO_MAX_STEPS = 400;
		int ALL_MAX_STEPS = 200;
		int MAX_STEPS = ALL_MAX_STEPS;
		int NUM_GAMES = 60;
		double THINKING_TIME = 1.0;
		
		/*HeuristicTerm heuristicTerm = null;
		Heuristics heuristics = new Heuristics(heuristicTerm);
		System.out.println("no heuristics");*/
		HybridMinimaxMCTS hybrid = new HybridMinimaxMCTS();
		AlphaBetaSearch alphabeta = new AlphaBetaSearch(/*heuristics*/);
		StochasticUCT uct = new StochasticUCT(1, 0);
		
		List<AI> ALL_AGENTS = new ArrayList<>();
		ALL_AGENTS.add(hybrid);
		ALL_AGENTS.add(alphabeta);
		ALL_AGENTS.add(uct);
		
		for(String gameName : GAME_NAMES) {
			System.out.println("New game:");
			System.out.println(gameName);
			
			List<String> options = new ArrayList<>();
			
			if(gameName == "Go.lud") {
				MAX_STEPS = GO_MAX_STEPS;
				options = List.of("Board Size/9x9");
			}
			else {
				MAX_STEPS = ALL_MAX_STEPS;
			}
			
			System.out.println("MAX_STEPS: " + MAX_STEPS);
			
			for(int i1 = 0; i1 < ALL_AGENTS.size(); i1++) {
				for(int i2 = i1+1; i2 < ALL_AGENTS.size(); i2++) {
					
					AI agent1 = ALL_AGENTS.get(i1);
					AI agent2 = ALL_AGENTS.get(i2);
					
					List<AI> AGENTS = new ArrayList<>();
					AGENTS.add(agent1);
					AGENTS.add(agent2);
					
					final EvalGamesSet evalGamesSet = 
							new EvalGamesSet(USE_GUI, MAX_WALL_TIME)
							.setGameName(gameName)
							.setGameOptions(options)
							.setGameLengthCap(MAX_STEPS)
							.setWarmingUpSecs(0)
							.setOutputSummary(true)
							.setAgents(AGENTS)
							.setNumGames(NUM_GAMES)
							.setMaxSeconds(THINKING_TIME)
							.setRotateAgents(true);
					
					evalGamesSet.startGames();
				}
			}
		}
	}
}