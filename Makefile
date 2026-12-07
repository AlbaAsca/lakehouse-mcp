# Runs inside the tools container: use ./mk <target> (mk.cmd on Windows).
DATASET := mkechinov/ecommerce-behavior-data-from-multi-category-store
MONTH ?= 2019-Oct
# 1% of the sessions, with one hour of the original passing per second: a month in about 12 minutes.
SAMPLE ?= 0.01
SPEEDUP ?= 3600
# Snapshots older than this go, along with the files only they use: time travel can no longer reach them.
TABLE ?= ecommerce.events
RETENTION ?= P7D

.PHONY: chaos-schema-drift chaos-consumer-down chaos-undo chaos-table up down download-data seed seed-sample test test-board evals chaos demo heal smoke expire ask profile-data maintain
up:
	docker compose up -d --build --wait
down:
	docker compose down
smoke:
	sh infra/smoke.sh
download-data:
	mkdir -p /data/raw
	kaggle datasets download $(DATASET) -f $(MONTH).csv -p /data/raw
# MODULE=<name> tests only that module: its dependencies are built and installed without running their tests.
test:
ifdef MODULE
	mvn -B -q -pl $(MODULE) -am -DskipTests install
	mvn -B -q -pl $(MODULE) verify
else
	mvn -B -q verify
endif
test-board:
	/opt/py/bin/python -m pytest tests -q
# Needs the stack up and the real CSV in /data/raw. Kaggle may deliver the file zipped.
seed:
	test -f /data/raw/$(MONTH).csv || unzip -o /data/raw/$(MONTH).csv.zip -d /data/raw
	rm -f producer/target/producer-*.jar
	mvn -B -q -pl producer -am -DskipTests package
	java -jar producer/target/producer-*.jar --input /data/raw/$(MONTH).csv --sample-rate $(SAMPLE) --speedup $(SPEEDUP)
# Needs the stack up, nothing else: the synthetic sample is in the repo. All of it, without waiting.
seed-sample:
	rm -f producer/target/producer-*.jar
	mvn -B -q -pl producer -am -DskipTests package
	java -jar producer/target/producer-*.jar --input testdata/synthetic-events.csv.gz --sample-rate 1 --speedup 1e12
	@echo "seed-sample: running it again duplicates the rows in the table (docker compose down -v starts clean)."
expire:
	docker compose run --rm --build expire-snapshots --table $(TABLE) --retention $(RETENTION)
# Merges the small data files of TABLE (for the person who runs it; agents only through the IT). Writes through the
# repair instance, so run it when the sink is quiet: a concurrent commit makes one of the two fail and it is retried.
MIN_FILES ?= 2
maintain:
	docker compose run --rm --build --no-deps --entrypoint java mcp-server -Xmx256m -Dloader.main=io.github.albaasca.lakehouse.mcp.CompactCommand -cp /app/mcp-server.jar org.springframework.boot.loader.launch.PropertiesLauncher --table $(TABLE) --min-files $(MIN_FILES)
# Q="question": read by the shell from the environment (make exports command-line variables), so quotes and
# apostrophes inside it reach the agent untouched. Starts the stack it needs if it is not up.
ask:
	@test -n "$$Q" || { echo 'Usage: ./mk ask Q="your question"' >&2; exit 2; }
	docker compose run --rm --build agent ask "$$Q"
# Aggregates of the real CSV (no rows, no identifiers) into docs/data-profile.md.
profile-data:
	sed -e 's|@CSV@|/data/raw/$(MONTH).csv|' -e 's|@OUT@|docs/data-profile.md|' infra/profile-data.sql | duckdb
# The repair cycle: the agent proposes, you answer y/N on this console, and only then is it approved and applied.
# Needs an interactive terminal (stdin) for the question.
heal:
	docker compose run --rm --build agent heal
# For the person who runs the demo: a question, a failure, and the agent repairing it with your approval.
DEMO_Q ?= Which five brands have the highest purchase revenue?
# ./mk demo SCENARIO=duplicates|empty-partition|schema-drift|consumer-down (default duplicates).
# Asks, injects the failure, repairs it with your y/N, and asks again to show the repaired table.
DEMO_SCENARIO ?= duplicates
demo:
	$(MAKE) ask Q="$(DEMO_Q)"
	$(MAKE) chaos SCENARIO="$(or $(SCENARIO),$(DEMO_SCENARIO))"
	$(MAKE) heal
	$(MAKE) ask Q="$(DEMO_Q)"
# Injects a failure into the real table: ./mk chaos SCENARIO=duplicates|empty-partition [TABLE=ns.table] [DAY=YYYY-MM-DD]
# [PERCENT=10]. Prints the JSON report (with the snapshot before the damage). Runs in the mcp-server image.
DAY ?= 2019-10-01
PERCENT ?= 10
#   consumer-down: stops the sink connector and produces LAG_SAMPLE of the synthetic events so the consumer lag grows.
#   Undo it with ./mk chaos-undo SCENARIO=consumer-down (starts connect again; the lag drains).
LAG_SAMPLE ?= 0.1
chaos:
	@test -n "$(SCENARIO)" || { echo 'Usage: ./mk chaos SCENARIO=duplicates|empty-partition|consumer-down [TABLE=ns.table] [DAY=YYYY-MM-DD] [PERCENT=10]' >&2; exit 2; }
	@case "$(SCENARIO)" in duplicates|empty-partition|consumer-down|schema-drift) ;; *) echo "Unknown SCENARIO '$(SCENARIO)': use duplicates, empty-partition, consumer-down or schema-drift" >&2; exit 2;; esac
	@if [ "$(SCENARIO)" = consumer-down ]; then $(MAKE) --no-print-directory chaos-consumer-down; elif [ "$(SCENARIO)" = schema-drift ]; then $(MAKE) --no-print-directory chaos-schema-drift; else $(MAKE) --no-print-directory chaos-table; fi
#   schema-drift: produces DRIFT_COUNT events with one extra optional field DRIFT_FIELD (SchemaDriftCommand); the sink drops it.
DRIFT_FIELD ?= coupon_code
DRIFT_COUNT ?= 20
chaos-schema-drift:
	rm -f producer/target/producer-*.jar
	mvn -B -q -pl producer -am -DskipTests package
	java -Dloader.main=io.github.albaasca.lakehouse.producer.SchemaDriftCommand -cp "$$(ls producer/target/producer-*.jar)" org.springframework.boot.loader.launch.PropertiesLauncher --field $(DRIFT_FIELD) --count $(DRIFT_COUNT)
	@echo '{"scenario":"schema-drift","field":"$(DRIFT_FIELD)","count":$(DRIFT_COUNT),"at":"'$$(date -u +%Y-%m-%dT%H:%M:%SZ)'","detect":"the sink drops the field until the column is added to the table"}'
chaos-consumer-down:
	docker compose stop connect
	rm -f producer/target/producer-*.jar
	mvn -B -q -pl producer -am -DskipTests package
	java -jar producer/target/producer-*.jar --input testdata/synthetic-events.csv.gz --sample-rate $(LAG_SAMPLE) --speedup 1e12
	@echo '{"scenario":"consumer-down","stopped":"connect","sampleRate":$(LAG_SAMPLE),"at":"'$$(date -u +%Y-%m-%dT%H:%M:%SZ)'","undo":"./mk chaos-undo SCENARIO=consumer-down"}'
chaos-undo:
	@test "$(SCENARIO)" = consumer-down || { echo 'Usage: ./mk chaos-undo SCENARIO=consumer-down (table scenarios: roll back to snapshotBefore)' >&2; exit 2; }
	docker compose start connect
chaos-table:
	docker compose run --rm --build --no-deps --entrypoint java mcp-server -Xmx256m -Dloader.main=io.github.albaasca.lakehouse.mcp.ChaosCommand -cp /app/mcp-server.jar org.springframework.boot.loader.launch.PropertiesLauncher $(SCENARIO) --table $(TABLE) --day $(DAY) --percent $(PERCENT)
# Cheap by default: the subset, at most EVAL_MAX_USD. EVAL_SCOPE=full for all the questions. Needs the stack up with the sample (seed-sample) and the model's API key.
EVAL_SCOPE ?= subset
EVAL_MODEL ?=
EVAL_MAX_USD ?= 0.50
evals:
	mvn -B -q -pl evals -am -DskipTests package
	$(if $(EVAL_MODEL),AGENT_MODEL="$(EVAL_MODEL)") java -jar evals/target/evals-*.jar --scope $(EVAL_SCOPE) --model "$(EVAL_MODEL)" --max-usd $(EVAL_MAX_USD)
