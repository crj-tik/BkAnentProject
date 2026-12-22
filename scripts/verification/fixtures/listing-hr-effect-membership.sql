-- 隔离域回执成员，不授正式能力。
CREATE TABLE listing_hr_domain_effect (
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,domain_effect CHAR(64) NOT NULL,
 PRIMARY KEY(case_ref,version_no), UNIQUE(domain_effect)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_domain_effect_item (
 domain_effect CHAR(64) NOT NULL,member_key VARCHAR(180) NOT NULL,PRIMARY KEY(domain_effect,member_key),
 FOREIGN KEY(domain_effect) REFERENCES listing_hr_domain_effect(domain_effect)
) ENGINE=InnoDB;
-- 同域原预备汇总不开放当前办理；只有精确中央回函可释放失效预备。
CREATE TABLE listing_hr_domain_prepare (
 case_ref CHAR(36) NOT NULL,version_no BIGINT NOT NULL,target_digest CHAR(64) NOT NULL,domain_prepared CHAR(64) NOT NULL,
 PRIMARY KEY(case_ref,version_no),UNIQUE(domain_prepared)
) ENGINE=InnoDB;
CREATE TABLE listing_hr_domain_prepare_item (
 domain_prepared CHAR(64) NOT NULL,member_key VARCHAR(180) NOT NULL,PRIMARY KEY(domain_prepared,member_key),
 FOREIGN KEY(domain_prepared) REFERENCES listing_hr_domain_prepare(domain_prepared)
) ENGINE=InnoDB;
