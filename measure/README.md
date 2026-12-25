# Measuring

Numbers for oCore, taken before and after the migration on the same kind of machine with the same steps.
This branch is never merged. Nothing here is plugin code.

- `RUN`: change this file to start a run (`quick` = one round to test the scripts, `full` = the real run).
  Nothing else starts one, so ordinary pushes cost no CI minutes.
- `plugins/`: the plugins' sources as they were measured (`COMMIT` names the commit), built with their own build scripts.
- `server.py`: boots real Paper and Folia with and without the plugins and saves raw data from the JVM.
- `jmh/`: JMH benchmarks of the code that runs often, against the real oStats jar.

Results: branch `ci-results`, `measure/<run id>/`.

`compare/`: which shared classes and methods are the same in the seven plugins (comments and plugin names left out).
Run it from a folder that holds the seven clones: `python3 measure/compare/cmp.py`, `diffs.py main ConfigFile`,
`methods.py`. `parse.py <results folder>` turns a measurement into the tables of the plan. Run `cmp.py` again before
oCore is built: the in-game session may change shared classes.
