# Shortcuts for common tasks. Run `make` or `make help` to list them.
.DEFAULT_GOAL := help
.PHONY: help build test clean temporal fake-bank server send-money-worker start-send-money-workflow \
	send-confirm-signal send-cancel-signal describe

SEND_MONEY_TASK_QUEUE := send-money

help: ## List the available commands
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  make %-30s %s\n", $$1, $$2}'

build: ## Compile the code
	mvn -q compile

test: ## Run the tests
	mvn test

clean: ## Delete build output
	mvn -q clean

temporal: ## Start the Temporal dev server, saved to temporal.db (Web UI at http://localhost:8233)
	temporal server start-dev --db-filename temporal.db

fake-bank: ## Start only the fake bank at http://localhost:7081/accounts (make server has its own)
	mvn -q compile exec:java@bank

server: ## Start the HTTP API at http://localhost:7080, with the fake bank and a worker it can crash (needs temporal)
	mvn -q compile exec:exec@server

send-money-worker: ## Start only a worker, without the server (needs temporal and fake-bank)
	mvn -q compile exec:java@worker

start-send-money-workflow: ## Start a transfer (needs the dev server and the worker)
	temporal workflow start --task-queue $(SEND_MONEY_TASK_QUEUE) --type SendMoneyWorkflow \
		--workflow-id send-money --input '{"from": "Sweta", "to": "Sam", "amount": 50, "onItsWayMs": 5000, "confirmMs": 120000}'

send-confirm-signal: ## Answer "yes, it's me" to the transfer that's waiting
	temporal workflow signal --workflow-id send-money --name confirm

send-cancel-signal: ## Answer "no, cancel it" to the transfer that's waiting
	temporal workflow signal --workflow-id send-money --name cancel

describe: ## Show the pollers on the task queue (is the worker up?)
	temporal task-queue describe --task-queue $(SEND_MONEY_TASK_QUEUE)
