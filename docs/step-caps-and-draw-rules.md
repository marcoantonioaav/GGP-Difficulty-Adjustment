# Step caps and draw rules

This note documents how each game's maximum number of steps (plies) was chosen
for the difficulty-adjustment experiment, and which official draw rules were
added. The values live in `ExperimentMatrix.GAMES` and `OfficialDrawRules`.

## Why a cap, and why draw rules

A game that reaches its step cap is stopped and scored as a draw. Cutting games
that would have ended on their own changes the results, so the target is that
**at least 90%, ideally 95%, of games end before the cap**.

Ludii 1.3.2's definitions of English Draughts, International Draughts, Xiangqi,
Shogi and Fanorona have **no draw rules at all**: their only `(end ...)` condition
is a win (e.g. "the opponent has no legal moves"). Chess has the 50-move rule
and stalemate, but no repetition rule. Go ends by two passes and forbids
repetition (superko). As a result, positions that the official rules declare
drawn (repetition, no progress) are played forever in Ludii, and no cap can make
those games "end naturally". The missing official rules were therefore added;
see [Official draw rules](#official-draw-rules).

## Data: two pilots with the experiment's own agents

Both pilots used the experiment's agents (`BetaStochasticUCT`,
`BetaStochasticMinimax`), the same step loop as the experiment, 1 s and 5 s
per move (the experiment uses 5 s for UCT and, since v8, 2.5 s for Minimax), 12 games per game, agent and thinking time,
a hard limit of 2000 plies, and **no added draw rules**. Game lengths without
draw rules are upper bounds for the lengths with them.

| Pilot | Players | Games | Data |
|---|---|---|---|
| Near-best benchmark (`ProgressPilot`), 2026-10-24/25 | both alpha 984.375 (the strongest configuration of the grid) | 432 | `docs/data/benchmark-best.csv` |
| Mixed-alpha pilot (`GameLengthPilot`), 2026-10-22/24 | alpha of each player drawn from {15.625, 250, 500, 750, 984.375} | 432 | `docs/data/game-lengths-1s-5s.csv` |

The near-best benchmark ran at Normal priority. Its first 7 minutes ran at
BelowNormal; the 19 games affected were replayed at Normal and the originals
kept in `docs/data/benchmark-belownormal-replaced.csv`
(see `docs/data/benchmark-priority-log.txt`).

## Rule used to choose the caps

1. **Base cap:** 1.1 x the longest game that ended in the near-best benchmark,
   rounded up to a multiple of 50, at least 100.
2. **Raise:** if more than 5% of the games that ended in *either* pilot ended
   beyond the base cap, the cap becomes 1.1 x the longest ended game across both
   pilots, rounded up to 50. The near-best benchmark alone underestimates the
   lengths produced by the weaker configurations the experiment also plays.
3. **Exception:** Minimax Fanorona was raised from 100 to 200 after the
   experiment itself cut 2 of its first 31 games (6.5%); the mixed pilot's
   longest ended Minimax Fanorona game was 152.

Games that did not end within 2000 plies are not used to set caps: a higher
cap cannot make them end. In the games with official draw rules they now end by
those rules.

## Caps per game and agent

"Ended" = ended within the 2000-ply pilot limit. "Beyond" = share of all ended
pilot games (both pilots) longer than the cap.

| Game | Agent | Near-best: ended, longest | Mixed: ended, longest | Base cap | Beyond base | **Final cap** | Beyond final |
|---|---|---|---|---|---|---|---|
| Go | UCT | 24/24, 472 | 24/24, 1027 | 550 | 6.2% | **1150** | 0.0% |
| Go | Minimax | 22/24, 1807 | 22/24, 1611 | 2000 | 0.0% | **2000** | 0.0% |
| Xiangqi | UCT | 24/24, 361 | 10/24, 622 | 400 | 8.8% | **700** | 0.0% |
| Xiangqi | Minimax | 20/24, 1772 | 7/24, 1331 | 1950 | 0.0% | **1950** | 0.0% |
| Shogi | UCT | 24/24, 946 | 21/24, 1883 | 1050 | 4.4% | **1050** | 4.4% |
| Shogi | Minimax | 8/24, 1955 | 7/24, 1887 | 2200 | 0.0% | **2200** | 0.0% |
| Chess | UCT | 24/24, 347 | 24/24, 1006 | 400 | 29.2% | **1150** | 0.0% |
| Chess | Minimax | 24/24, 163 | 24/24, 411 | 200 | 25.0% | **500** | 0.0% |
| International Draughts | UCT | 18/24, 187 | 19/24, 1200 | 250 | 5.4% | **1350** | 0.0% |
| International Draughts | Minimax | 23/24, 149 | 19/24, 154 | 200 | 0.0% | **200** | 0.0% |
| English Draughts | UCT | 19/24, 1854 | 14/24, 1689 | 2050 | 0.0% | **2050** | 0.0% |
| English Draughts | Minimax | 22/24, 148 | 18/24, 591 | 200 | 5.0% | **700** | 0.0% |
| Fanorona | UCT | 23/24, 466 | 21/24, 707 | 550 | 2.3% | **550** | 2.3% |
| Fanorona | Minimax | 24/24, 81 | 24/24, 152 | 100 | 2.1% | **200** (exception) | 0.0% |
| Reversi | UCT | 24/24, 64 | 24/24, 65 | 100 | 0.0% | **100** | 0.0% |
| Reversi | Minimax | 24/24, 69 | 24/24, 65 | 100 | 0.0% | **100** | 0.0% |
| Connect Four | UCT | 24/24, 42 | 24/24, 44 | 100 | 0.0% | **100** | 0.0% |
| Connect Four | Minimax | 24/24, 34 | 24/24, 44 | 100 | 0.0% | **100** | 0.0% |

Every final cap keeps at least 95% of the pilot games that ended below the
cap. Two pairs stay above 0%, under the 5% threshold: UCT Shogi (games of 1483
and 1883 plies) and UCT Fanorona (one game of 707 plies).

## Official draw rules

Implemented in `src/main/OfficialDrawRules.java`, checked after every ply.
"Progress" (a capture, or a move of the piece type named below) resets the
no-progress counters and the repetition history, since earlier positions can
no longer recur.

| Game | Rules added | Source |
|---|---|---|
| Chess | threefold repetition; dead position by insufficient material (K-K, K+minor-K, K+B-K+B with bishops on the same colour) | FIDE Laws (Ludii already has the 50-move rule and stalemate) |
| Xiangqi | threefold repetition; 60 moves (120 plies) without a capture | Asian/Chinese Xiangqi rules |
| Shogi | sennichite: the same position (board, pieces in hand, side to move) four times | JSA rules |
| English Draughts | threefold repetition; 40 moves each (80 plies) without a capture or a man (uncrowned piece) move | WCDF rules |
| International Draughts | threefold repetition; 25 moves each (50 plies) with only king moves and no capture; 3 pieces with a king vs a lone king: draw after 16 moves each (32 plies); 2 or fewer pieces with a king vs a lone king: 5 moves each (10 plies) | FMJD rules |
| Go, Reversi, Connect Four, Fanorona | none added | Go's rules are complete in Ludii; Reversi and Connect Four always end; no standard draw rule is known for Fanorona |

Position identity for repetition is Ludii's `State.fullHash()`: board and
hands (`stateHash`) plus side to move and pending-move state.

Simplifications:

- Perpetual check (Shogi, Xiangqi) and perpetual chase (Xiangqi) lose under the
  official rules; here they are draws by repetition.
- Shogi's impasse (jishogi) point rule is not modelled.
- Xiangqi rule sets differ on the move limit; 60 moves (Chinese association)
  was used, some rule sets use 50.

## Consequences to report

- With the official rules, games between configurations that steer toward
  drawish positions often end by repetition early: in the first hours of the
  run, every Minimax Xiangqi and Minimax Shogi game was a repetition draw,
  mostly within 13-52 plies. This is a result of the agents under the official
  rules, not a cap effect.
- Fanorona has no draw rule, so its never-ending games (2.3% of UCT pilot
  games ended beyond the cap; others never ended) are cut at the cap and
  scored as draws. In the run (check of 2026-10-27), 34% of UCT and 13% of
  Minimax Fanorona games were cut, almost all between middle configurations:
  every UCT alpha 500 vs alpha 500 game so far (14/14) and 11/32 Minimax ones,
  against 7/40 (UCT) and 1/69 (Minimax) for alpha 984.375 self-play. These
  games shuffle without ending; a higher cap would only make them longer.
  Decision (2026-10-27): keep the cap and report cut games as draws, rather
  than add a non-official repetition rule for Fanorona.
- Every game in the experiment records its length, how it ended (naturally, at
  the cap, or by which official draw rule) and its search effort per move.
  `run-matrix.ps1 -Report` shows the cut and draw-rule rates per search, so the
  95% target can be checked on the real data.

## History

- v4 (before 2026-10-22): 100 steps for Chess, English Draughts, Reversi,
  Connect Four, Fanorona; 300 for Go, Xiangqi, Shogi, International Draughts.
  Most Go, Xiangqi and Shogi games and many Chess games were cut.
- 2026-10-25 17:03: caps from the base rule only, plus a capture-only stand-in
  for the draw rules. The stand-in drew every Minimax Xiangqi and Shogi game
  out of the opening and was replaced the same day by the official rules
  (restart 23:19).
- 2026-10-26 05:54: raise rule applied (7 caps raised), restart.

## Reproducing

```bash
java -cp "build/pilot-classes;lib/Ludii-1.3.2.jar;lib/commons-math3-3.6.1.jar" main.ProgressPilot --games-per-cell 12 --thinking 1,5 --alpha 984.375 --hard-cap 2000 --out build/pilot/benchmark-best.csv
```

```bash
java -cp "build/pilot-classes;lib/Ludii-1.3.2.jar;lib/commons-math3-3.6.1.jar" main.GameLengthPilot --games-per-cell 12 --thinking 1,5 --hard-cap 2000 --out build/pilot/game-lengths-1s-5s.csv
```

Both pilots are resumable and use fixed random seeds, so the same arguments
give the same list of games (outcomes vary with timing).
