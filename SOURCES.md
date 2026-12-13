# Sources

Papers and documentation consulted for this project, grouped by what they informed. Add every source
that informed a decision, with what it was used for. The paper should cite only those that support its
final methods.

*Checked* says how far each entry was verified: **record** means the citation was confirmed in
bibliographic or secondary sources, and the original was not read. Read the original before citing it.

## Game system

- Piette, É., Soemers, D. J. N. J., Stephenson, M., Sironi, C. F., Winands, M. H. M., & Browne, C.
  (2020). **Ludii - The Ludemic General Game System.** *ECAI 2020*, Frontiers in Artificial Intelligence
  and Applications 325, 411-418. https://arxiv.org/abs/1905.05013. The games, UCT and alpha-beta search
  the experiment builds on (Ludii 1.3.2). Checked: record.

## Sequential testing (docs/difficulty-search.md)

- Wang, S. K., & Tsiatis, A. A. (1987). **Approximately Optimal One-Parameter Boundaries for Group
  Sequential Trials.** *Biometrics*, 43(1), 193-199. https://doi.org/10.2307/2531959. The shape of the
  stopping threshold (Delta = 0.25); our critical values come from our own simulation. Checked: record.
- Pocock, S. J. (1977). **Group Sequential Methods in the Design and Analysis of Clinical Trials.**
  *Biometrika*, 64(2), 191-199. The constant threshold, Delta = 0.5 in the family above. Checked: record.
- O'Brien, P. C., & Fleming, T. R. (1979). **A Multiple Testing Procedure for Clinical Trials.**
  *Biometrics*, 35(3), 549-556. The threshold that is strictest early, Delta = 0. Checked: record.
- Armitage, P., McPherson, C. K., & Rowe, B. C. (1969). **Repeated Significance Tests on Accumulating
  Data.** *Journal of the Royal Statistical Society, Series A*, 132(2), 235-244. Testing again and again
  as data accumulate inflates false positives: the problem with the v7 test. Checked: record.
- Lan, K. K. G., & DeMets, D. L. (1983). **Discrete Sequential Boundaries for Clinical Trials.**
  *Biometrika*, 70(3), 659-663. Alpha spending, the more general way to get a threshold that loosens;
  considered, not used, because our looks are fixed in advance. Checked: record.
- SAS Institute. **The SEQDESIGN Procedure**, *SAS/STAT User's Guide*.
  https://support.sas.com/documentation/cdl/en/statug/63962/HTML/default/statug_seqdesign_sect013.htm.
  Reference for how these boundary families relate.
- Pampallona, S., & Tsiatis, A. A. (1994). **Group Sequential Designs for One-Sided and Two-Sided Hypothesis
  Testing with Provision for Early Stopping in Favor of the Null Hypothesis.** *Journal of Statistical Planning
  and Inference*, 42, 19-45. https://doi.org/10.1016/0378-3758(94)90187-2. Stopping early when the difference
  looks small, in the same family of boundaries. Our cut-offs are not taken from it. Checked: record.
- Lan, K. K. G., Simon, R., & Halperin, M. (1982). **Stochastically Curtailed Tests in Long-Term Clinical
  Trials.** *Communications in Statistics, Part C: Sequential Analysis*, 1(3), 207-219. Stopping when a
  significant result has become unlikely. Checked: record.
- **Design of nonbinding futility analysis in clinical trials.** Vignette of the R package *grpseq*.
  https://cran.r-project.org/web/packages/grpseq/vignettes/futility_design.html. Non-binding rules keep the
  false-positive rate and cost power, which has to be evaluated. Checked: search summary.
- Cochran, W. G. (1954). **Some Methods for Strengthening the Common chi-squared Tests.** *Biometrics*, 10(4),
  417-451. https://doi.org/10.2307/3001616. Combining 2 x 2 tables over strata. Checked: record.
- Mantel, N., & Haenszel, W. (1959). **Statistical Aspects of the Analysis of Data From Retrospective Studies of
  Disease.** *Journal of the National Cancer Institute*, 22(4), 719-748. https://doi.org/10.1093/jnci/22.4.719.
  The stratified test that ours generalizes. Checked: record.
- Mantel, N. (1963). **Chi-Square Tests with One Degree of Freedom; Extensions of the Mantel-Haenszel
  Procedure.** *Journal of the American Statistical Association*, 58(303), 690-700.
  https://doi.org/10.1080/01621459.1963.10500879. The mean score test of the head-to-head comparison. Checked:
  record.
- Landis, J. R., Heyman, E. R., & Koch, G. G. (1978). **Average Partial Association in Three-Way Contingency Tables:
  A Review and Discussion of Alternative Tests.** *International Statistical Review*, 46, 237-254. The generalized
  test for more than two outcomes, here win, draw and loss. Checked: record.
- Kahan, B. C., & Morris, T. P. (2012). **Improper analysis of trials randomised using stratified blocks or
  minimisation.** *Statistics in Medicine*, 31(4), 328-340. https://doi.org/10.1002/sim.4431. Balancing groups
  on a factor and then ignoring it in the test makes the test conservative (fewer false positives, less
  power). Here the factor is who moves first. Checked: record.
- Stockfish developers. **Fishtest Mathematics.**
  https://official-stockfish.github.io/docs/fishtest-wiki/Fishtest-Mathematics.html. Engine testing with
  sequential tests and pairs of games with the sides swapped. Checked: search summary.

## Playing strength and thinking time (docs/cpu-budget-and-quiet-cores.md)

Searched on 2026-11-29 for how much strength a small loss of search time costs, when choosing the
sibling-load limit. None gave a figure that applies here, so the limit does not rest on them.

- Silver, D., et al. (2017). **Mastering Chess and Shogi by Self-Play with a General Reinforcement Learning
  Algorithm.** https://arxiv.org/abs/1712.01815. Strength against thinking time, MCTS and alpha-beta.
- Tian, Y., et al. (2019). **ELF OpenGo: An Analysis and Open Reimplementation of AlphaZero.**
  https://arxiv.org/abs/1902.04522. About 200 Elo per doubling of rollouts in Go.
- Jones, A. L. (2021). **Scaling Scaling Laws with Board Games.** https://arxiv.org/abs/2104.03113. Hex.
- Junghanns, A., Schaeffer, J., Brockington, M., Bjornsson, Y., & Marsland, T. (1997). **Diminishing Returns for
  Additional Search in Chess.** *Advances in Computer Chess 8*. https://staff.ru.is/yngvi/bib/JunghannsSBBM97.bib.txt.
  One more ply scores about 80% in chess; returns diminish. Read when weighing 2.5 s against 5 s per move.
- Heinz, E. A. **Relating Search Depth to the Strength of Chess Programs.**
  https://people.csail.mit.edu/heinz/dt/node49.html. Questions the evidence for diminishing returns, and how many
  games it takes to show them.
- **MCTS scalability in Go** (2N against N simulations, 9 x 9 board; thesis or paper, title not recorded).
  https://core.ac.uk/download/50061135.pdf. Doubling the simulations won about 71% at 1,000 and 61% at 256,000.
- Neumann, O., & Gros, C. (2022). **Scaling Laws for a Multi-Agent Reinforcement Learning Model.**
  https://arxiv.org/abs/2210.00849.

Checked: search summaries only.

## Official game rules (docs/step-caps-and-draw-rules.md)

The draw rules follow the FIDE Laws of Chess, the JSA rules (Shogi), the Asian/Chinese association rules
(Xiangqi), the WCDF rules (English Draughts) and the FMJD rules (International Draughts). The editions
and links consulted were not recorded; look them up before citing.
