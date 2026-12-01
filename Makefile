BASE_PYTHON ?= /usr/bin/python3
PYTHON := .skill-venv/bin/python
PIP := .skill-venv/bin/pip
VENV_STAMP := .skill-venv/.installed

.PHONY: bootstrap check check-platform package-platform backup

bootstrap: $(VENV_STAMP)

$(VENV_STAMP): requirements-skill.txt
	$(BASE_PYTHON) -m venv .skill-venv
	$(PIP) install -r requirements-skill.txt
	touch $(VENV_STAMP)

check: $(VENV_STAMP)
	$(PYTHON) -m unittest discover -s tests -v
	$(PYTHON) scripts/validate-skill.py plugins/mindtrain/skills/mindtrain

check-platform:
	mvn test

package-platform:
	mvn -DskipTests package

# Timestamped pg_dump of a running MindTrain PostgreSQL container, verified
# with pg_restore --list. Override as needed, e.g.:
#   make backup MINDTRAIN_PG_CONTAINER=mindtrain-dev-postgres-1 \
#     MINDTRAIN_BACKUP_DIR=/volume1/backup/mindtrain MINDTRAIN_BACKUP_KEEP=14
MINDTRAIN_PG_CONTAINER ?= core-only-postgres-1
MINDTRAIN_BACKUP_DIR ?= backup
MINDTRAIN_BACKUP_KEEP ?= 0

backup:
	MINDTRAIN_PG_CONTAINER='$(MINDTRAIN_PG_CONTAINER)' \
	MINDTRAIN_BACKUP_DIR='$(MINDTRAIN_BACKUP_DIR)' \
	MINDTRAIN_BACKUP_KEEP='$(MINDTRAIN_BACKUP_KEEP)' \
	sh deploy/scripts/backup.sh
