# forecast

The rest of Freshet simulates rivers from physics. This part asks a different question: **given only the weather, how well
can a neural network trained on measured rivers reproduce daily flow, and is it better than much simpler models?**

It is simulation, not forecasting in the "what happens tomorrow" sense. The flow for a day is computed from weather up to
and including that day. No model here is ever shown observed flow as an input, not even yesterday's.

## Results

<!-- results:start -->
**Known gauges, later years** (60 basins, 2005-10-01 to 2020-09-30)

| Method | NSE | KGE | Peak-flow bias, % | Basins where it beats the LSTM (NSE / KGE) | LSTM's NSE lead |
|---|---|---|---|---|---|
| LSTM, mean of 5 seeds | **0.76** (0.63 to 0.82) | **0.78** (0.66 to 0.84) | **-9** (-19 to 1) |  |  |
| Bucket model, mean of 5 calibrations | **0.68** (0.57 to 0.76) | **0.74** (0.58 to 0.82) | **-8** (-17 to 1) | 13 / 18 | 0.07 (0.04 to 0.09) |
| Ridge regression per basin | **0.55** (0.47 to 0.62) | **0.59** (0.47 to 0.68) | **-40** (-46 to -30) | 4 / 7 | 0.18 (0.16 to 0.21) |
| Average year | **0.13** (0.02 to 0.28) | **0.11** (-0.11 to 0.41) | **-71** (-79 to -50) | 1 / 1 | 0.53 (0.46 to 0.61) |

Single LSTM seeds: median NSE 0.74 to 0.76.

**Gauges never seen in training, later years** (60 basins, 2005-10-01 to 2020-09-30)

| Method | NSE | KGE | Peak-flow bias, % | Basins where it beats the LSTM (NSE / KGE) | LSTM's NSE lead |
|---|---|---|---|---|---|
| LSTM, mean of 3 seeds | **0.46** (0.22 to 0.67) | **0.47** (0.23 to 0.62) | **-9** (-38 to 15) |  |  |
| Bucket model, mean over the five nearest gauges' parameters | **0.44** (0.09 to 0.61) | **0.47** (0.25 to 0.58) | **-12** (-33 to 27) | 24 / 25 | 0.02 (-0.01 to 0.14) |
| Ridge regression, all basins pooled | **0.28** (0.16 to 0.39) | **0.27** (0.11 to 0.41) | **-63** (-73 to -38) | 14 / 12 | 0.23 (0.16 to 0.27) |
| Average year of the nearest gauge | **-0.01** (-0.14 to 0.06) | **-0.15** (-0.27 to 0.12) | **-72** (-84 to -52) | 8 / 10 | 0.44 (0.35 to 0.64) |

Single LSTM seeds: median NSE 0.45 to 0.48.

Scores show the **median** over basins and, in brackets, the lower and upper quartile. The lead is the median
over basins of the LSTM's NSE minus the method's, with a 95% bootstrap interval from resampling basins.

Median NSE by climate. The last column is the median over those basins of the LSTM's NSE minus the bucket
model's, and how often the LSTM is the better of the two:

| | Basins | LSTM | Bucket | Ridge | Average year | Lead over the bucket model |
|---|---|---|---|---|---|---|
| known, wet | 36 | 0.77 | 0.70 | 0.57 | 0.13 | 0.04 (25 of 36) |
| known, dry | 16 | 0.59 | 0.55 | 0.36 | 0.06 | 0.11 (15 of 16) |
| known, snowy | 8 | 0.87 | 0.76 | 0.58 | 0.55 | 0.10 (7 of 8) |
| unseen, wet | 36 | 0.57 | 0.55 | 0.36 | 0.01 | 0.00 (18 of 36) |
| unseen, dry | 16 | 0.17 | 0.11 | 0.07 | -0.11 | 0.21 (11 of 16) |
| unseen, snowy | 8 | 0.77 | 0.49 | 0.30 | 0.26 | 0.28 (7 of 8) |
<!-- results:end -->

![Share of basins reaching each score, for both experiments](results/skill.png)

**At gauges it was trained on, the network is the best of the four.** It beats the calibrated bucket model at 47 of 60
gauges by NSE and 42 by KGE. A single network, without averaging five seeds, loses to it at 14 to 19 gauges.

**At gauges it has never seen, it does not clearly beat the bucket model.** The medians are 0.46 and 0.44, the bucket model
is better at 24 of 60 gauges, and the interval for the lead includes zero. Its advantage there is in snowy basins, where it
is better at 7 of 8, and in dry ones, at 11 of 16. In wet ones, which are more than half of all, there is none.

Where the network fails:
- *Rivers that carry little of their rain.* At the seven gauges where less than 15% of the rain becomes flow, its median
  NSE is 0.23 even when trained on them, against 0.78 elsewhere. Six of the seven are in dry country, where we suspect that
  a few storms decide the score and one weather pixel often misses them.
- *Unseen rivers that do not behave like their climate.* The worst case is Castle Creek, South Dakota, with an NSE of -531:
  only 11% of its rain reaches the gauge, and the network puts its peaks about 18 times too high. The bucket model fails there
  too (-88). A likely cause, not tested, is that nothing in the inputs describes soil or rock.
- *Peaks.* At known gauges the highest flows are 9% too low at the median gauge, and at least 19% too low at a quarter of
  them. At unseen gauges they are typically off by a third in either direction. The bucket model is no better or worse.

![A year of measured and simulated flow at the best, median and worst gauge](results/hydrographs.png)

## Data

| | Source | Used for |
|---|---|---|
| Daily mean flow | [USGS NWIS](https://waterservices.usgs.gov/) daily values, parameter 00060 | target |
| Gauge position, drainage area | USGS NWIS site service | inputs, unit conversion |
| Rain, temperature, sunlight, humidity, day length | [Daymet v4](https://daymet.ornl.gov/) single-pixel API | inputs |

Daymet: Thornton, M.M., R. Shrestha, Y. Wei, P.E. Thornton, S-C. Kao, and B.E. Wilson. 2022. Daymet: Daily Surface Weather
Data on a 1-km Grid for North America, Version 4 R1. ORNL DAAC, Oak Ridge, Tennessee, USA.
https://doi.org/10.3334/ORNLDAAC/2129

60 gauges across the United States, 1980 to 2020, with drainage areas from 27 to 2150 km². The list
([gauges.csv](src/freshet_forecast/gauges.csv)) was written down from knowledge of the CAMELS and HCDN sets of rivers with
little regulation; that membership was not re-checked, because those lists live on other hosts. `fetch` checks everything
the USGS service can confirm: that the number exists, is a stream, has the expected river name and a usable area, and has
flow on at least 95% of the days in each period. Four of 64 candidates failed, all for missing flow;
[results/gauges.csv](results/gauges.csv) has the reason for each. The list first held 13 more, in wet regions that were
already well covered; they were removed before any model was fitted, to keep training affordable.

**The weather is one 1 km pixel at the gauge, not a basin average.** That is a crude stand-in. Gauges sit at the bottom of
their basins, so in mountains the pixel is too warm and too dry: at 5 of the 60 gauges, more water left by the river in the
training years than fell on the pixel.

Daymet leaves out 31 December in leap years; that day is interpolated.

## Method

**Time split.** Train on October 1980 to September 2000, choose settings on 2000 to 2005, report on 2005 to 2020.

**Two experiments.**
1. *Known gauges*: every gauge is in training; the test is later years.
2. *Unseen gauges*: five folds of 12 gauges. Each fold is predicted by models that never saw any flow from those gauges,
   again on the later years.

**The network** ([network.py](src/freshet_forecast/network.py)) is one LSTM with 128 hidden units for all basins. For each
day it reads the 271 to 365 days of weather ending on that day (rain and snow, highest and lowest temperature, sunlight,
vapour pressure, day length) and nine fixed facts about the basin: area, latitude, elevation, and six climate indices
computed from training-period weather only. The loss is squared error divided by each basin's own variability, so a dry
creek counts as much as a wet river. The epoch with the lowest validation loss is kept. Size (64 or 128) and dropout (0.2 or
0.4) were chosen by validation loss ([tuning.json](results/tuning.json)). The larger size won, so a larger one still might
do better; it was not tried because of its cost on a CPU.

**The baselines**
- *Average year*: the mean flow for each day of the year.
- *Ridge regression* on 32 lagged weather features: rain on each of the last ten days, longer running means of rain,
  snowfall and temperature, and the season.
- *Bucket model* ([bucket.py](src/freshet_forecast/bucket.py)): a 12-parameter model in the HBV family with degree-day snow,
  a soil store, two draining stores and a delay, calibrated on each basin by differential evolution. One parameter
  rescales the rain, which lets it correct the single-pixel problem basin by basin.

For unseen gauges the baselines may not use the gauge's flow either. The bucket model is run with the parameters of each of
the five nearest training gauges and the results averaged; on validation years this scored 0.47 against 0.33 for the nearest
gauge alone. The average year comes from the nearest gauge. One ridge regression is fitted to all training basins, with the
basin facts as extra features.

**Scores.** NSE (1 is perfect, 0 is no better than the mean flow), KGE (1 is perfect, -0.41 is the mean flow), and
the error in the volume of the highest 2% of days. Each is computed per basin and summarised by quartiles.

**Keeping the test period out.** Fitting code receives arrays cut off at September 2005. The tests, on made-up basins, also
refit every model with the later years scrambled and require the same fit, and rerun the unseen-gauge experiment with
nonsense flow at the held-out gauges and require the same predictions there.

## Limits

- The weather is measured, not forecast. Expect lower scores with forecast weather.
- One weather pixel stands in for a whole basin (see Data).
- The rivers were picked for little regulation and long records. The results say nothing about dammed or urban rivers.
- Daily means hide short floods: a flash flood can come and go within one value.
- The network's size and dropout, and the number of donor gauges for the bucket model, were chosen on 2000 to 2005 scores
  that included the gauges later held out, so the unseen-gauge results are not perfectly blind to them. Weights, stopping
  epoch and donor parameters never used a held-out gauge's flow.
- The interval for the lead reflects the choice of gauges only, and treats neighbouring gauges as independent.
- The test years were scored after every choice above was final. They were scored twice: the second run changed a figure
  legend and added the last table column, and gave the same scores.

## Run it

Needs [uv](https://docs.astral.sh/uv/). From this directory:

```
uv run freshet-forecast fetch      # about 50 MB; took 20 minutes, mostly waiting for USGS
uv run freshet-forecast tune       # optional: repeats the choice of network size
uv run freshet-forecast train      # fits everything; hours on a CPU
uv run freshet-forecast evaluate   # rewrites results/ and the tables above
uv run pytest
```

On a 12-thread laptop processor busy with other work, tuning took 2.4 hours, the bucket calibrations about as long
alongside it, and the 20 networks 4.9 hours.

`fetch` and `train` skip work already on disk (`data/` and `runs/`, both ignored by git), so delete `runs/` after changing
the gauge list. Seeds are fixed and each fit uses one thread, so a rerun on the same machine should give the same weights;
another CPU or PyTorch version may differ slightly. USGS occasionally revises old records; `metrics.json` holds a hash of the
exact data used.

The lock file pins the CPU build of PyTorch. Training uses a GPU if PyTorch can see one, which needs a CUDA build instead;
that path has not been tried.
