# The shared Jenkins. Every command reads its secrets from AWS (settings.env).
# Your AWS profile and config file can go in .env (see .env.example).
-include .env
export
SHELL := /bin/bash
.DEFAULT_GOAL := help

.PHONY: help aws-login secrets import up stop key check

help: ## Show this list
	@grep -hE '^[a-z-]+:.*##' $(MAKEFILE_LIST) | awk -F':.*## ' '{printf "  %-12s %s\n", $$1, $$2}'

aws-login: ## Sign in to AWS
	@config="$${JENKINS_AWS_CONFIG_FILE:-$$HOME/.aws/config}"; \
	AWS_CONFIG_FILE="$${config/#\~/$$HOME}" aws sso login --profile "$${JENKINS_AWS_PROFILE:-atrium-infra}"

secrets: ## Type in the secrets of Jenkins, or replace one
	@scripts/jenkins.sh secrets

import: ## Copy the secrets of an older Jenkins: make import FROM=rehearsal/ci
	@scripts/jenkins.sh import "$(FROM)"

up: ## Start Jenkins, or apply new settings
	@scripts/jenkins.sh up

stop: ## Stop Jenkins and keep its data
	@scripts/jenkins.sh stop

key: ## Print the public key that every server must know
	@scripts/jenkins.sh key

check: ## Check the scripts, the library and the Jenkins settings
	@scripts/check.sh
