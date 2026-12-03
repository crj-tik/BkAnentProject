package com.bkanent.listing.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ListingCorrectionRecordMapper {
    @Insert("""
            INSERT INTO listing_correction_record(id,listing_id,operator_user_id,previous_version,resulting_version,
              changed_fields,occurred_at,index_event_id)
            VALUES (#{id},#{listingId},#{actor},#{previousVersion},#{nextVersion},#{fields},CURRENT_TIMESTAMP,#{event})
            """)
    int append(@Param("id") String id, @Param("listingId") long listingId, @Param("actor") long actor,
               @Param("previousVersion") long previousVersion, @Param("nextVersion") long nextVersion,
               @Param("fields") String fields, @Param("event") String eventId);
}
