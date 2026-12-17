.PHONY: test
test:
	javac --release 17 -Xlint:all -d build gen/Generate.java src/greenpack/*.java test/*.java
	sh test/generate.sh java
	gzip -dc test/vectors.gz | java -cp build Test
	java -cp build Test 365 <test/maps.txt
