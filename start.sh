#!/bin/bash

java -jar target/dev-patron-payment-full-0.0.1-SNAPSHOT.jar -c patrons.csv -m "DEV pool patron rewards for epoch $1"
