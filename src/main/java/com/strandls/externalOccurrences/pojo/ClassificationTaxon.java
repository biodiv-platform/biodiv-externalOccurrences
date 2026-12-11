package com.strandls.externalOccurrences.pojo;

/** A taxon named by GBIF's classification columns, e.g. rank family and name Hesperiidae */
public class ClassificationTaxon {
	/** kingdom, phylum, class, order, family, genus or species */
	private String rank;
	/** Value of that column, e.g. Hesperiidae or Panthera tigris */
	private String name;
	/** Optional; also has to match, for genus and species names used in more than one kingdom */
	private String kingdom;

	public ClassificationTaxon() {
	}

	public ClassificationTaxon(String rank, String name, String kingdom) {
		this.rank = rank;
		this.name = name;
		this.kingdom = kingdom;
	}

	public String getRank() {
		return rank;
	}

	public void setRank(String rank) {
		this.rank = rank;
	}

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getKingdom() {
		return kingdom;
	}

	public void setKingdom(String kingdom) {
		this.kingdom = kingdom;
	}
}
