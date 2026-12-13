"""Critical values of main.SequentialDifferenceTest: at most 5% false positives over all looks of a comparison, for
every draw rate, strength and first-player advantage tried. The early stop is ignored here (it can only lower them).

Usage: python pilots/comparison-test/calibrate.py   (~50 s)
"""
import simulation as sim
from simulation import np

CRITICAL_MIX, CRITICAL_HEAD_TO_HEAD = 7.2, 5.2   # as in SequentialDifferenceTest
BATCH = 20000


def mix_statistic(rng, skill, draw, advantage):
    return sim.stratified(*(sim.results(rng, BATCH, skill, draw, advantage) for _ in range(2)))


def head_to_head_statistic(rng, _, draw, advantage):
    return sim.head_to_head(*sim.results(rng, BATCH, 0, draw, advantage))


def report(name, statistic, critical, skills):
    rng = np.random.default_rng(11)
    cases = [(skill, draw, advantage) for skill in skills
             for draw in (0, .05, .1, .2, .3, .45, .6, .75, .9, .97) for advantage in (0, .5, 1, 2, 3)]
    hardest = sorted(((np.quantile(statistic(rng, *case).max(axis=1), .95), case) for case in cases), reverse=True)[:6]
    print(f"{name}: false positives at critical value {critical}, hardest of {len(cases)} cases")
    for _, case in hardest:
        reached = [(statistic(rng, *case) >= critical - sim.TOLERANCE).any(axis=1).mean() for _ in range(10)]
        values = np.concatenate([statistic(rng, *case).max(axis=1) for _ in range(5)])
        print(f"  strength {case[0]}, draws {case[1]}, first-player advantage {case[2]}: {100 * np.mean(reached):.2f}%"
              f"   (5% at {np.quantile(values, .95):.2f})")


if __name__ == "__main__":
    report("mix through a shared opponent", mix_statistic, CRITICAL_MIX, (0, 1, 2, 3))
    report("head to head", head_to_head_statistic, CRITICAL_HEAD_TO_HEAD, (0,))
