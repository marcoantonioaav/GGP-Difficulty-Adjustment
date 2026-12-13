"""Should the comparison take into account who starts? Detection of three tests at the same 5% false positives:
pooled (one win/draw/loss table per setting), separate (a chi-squared per starting side, added) and stratified
(Cochran-Mantel-Haenszel, used by main.SequentialDifferenceTest).

Usage: python pilots/comparison-test/stratification.py   (~50 s)
"""
import simulation as sim
from simulation import np

RUNS = 10000
NULLS = [(skill, draw, advantage) for skill in (0, 1, 2, 3) for draw in (0, .1, .3, .6, .9) for advantage in (0, 1, 2)]


def imbalance(x, y):
    total = x + y
    return np.divide((x - y) ** 2, total, out=np.zeros_like(total), where=total > 0)


def pooled(a, b, games):
    return sum(imbalance(a[0][i] + a[1][i], b[0][i] + b[1][i]) for i in range(3)) * sim.weight(games)


def separate(a, b, games):
    return sum(imbalance(a[side][i], b[side][i]) for side in (0, 1) for i in range(3)) * sim.weight(games)


TESTS = (pooled, separate, sim.stratified)


def maxima(rng, skill_a, skill_b, draw, advantage, games):
    a, b = (sim.results(rng, RUNS, skill, draw, advantage, games) for skill in (skill_a, skill_b))
    return [test(a, b, games).max(axis=1) for test in TESTS]


def main():
    rng = np.random.default_rng(9)
    critical = {}
    for games in (20, 40, 50):
        nulls = [[np.quantile(x, .95, method="higher") for x in maxima(rng, s, s, d, v, games)] for s, d, v in NULLS]
        critical[games] = np.max(nulls, axis=0) + 1e-3
        print(f"at most {games} games: critical values (pooled, separate, stratified) {np.round(critical[games], 2)}")
    print("detected %, pooled/separate/stratified; starter = first player's score between equals")
    for a in (.9, .8):
        for draw in (0, .6):
            for advantage, starter in ((0, 50), (1, 73), (2, 88), (4, 98)):
                cells = []
                for games, limits in critical.items():
                    found = maxima(rng, sim.logit(a), 0, draw, advantage, games)
                    cells.append(f"max {games}: " + "/".join(f"{100 * (x >= c).mean():.0f}" for x, c in zip(found, limits)))
                print(f"  score {a} v 0.5, draws {draw}, starter {starter}%   " + "   ".join(cells))


if __name__ == "__main__":
    main()
