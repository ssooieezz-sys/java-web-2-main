package com.example.demo.model.service;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import com.example.demo.model.domain.Enrollment;
import com.example.demo.model.domain.Member;
import com.example.demo.model.domain.Post;
import com.example.demo.model.repository.EnrollmentRepository;
import com.example.demo.model.repository.MemberRepository;
import com.example.demo.model.repository.PostRepository;
import com.example.demo.model.dto.Notification;
import com.example.demo.model.dto.SeatMessage;
import org.springframework.context.ApplicationEventPublisher;

@Service // [11주차] 단계 4 : 신청 서비스
public class EnrollmentService {
    @Autowired
    private EnrollmentRepository enrollmentRepository;
    @Autowired
    private PostRepository postRepository;
    @Autowired
    private MemberRepository memberRepository;
    @Autowired
    private ApplicationEventPublisher eventPublisher;

    // 내 신청 내역
    public List<Enrollment> findMine(String username) {
        return enrollmentRepository.findByMember_UsernameOrderByIdDesc(username);
    }

    // 단계 4 : 바구니의 모집글을 한 번에 신청 확정
    @Transactional // 단계 5 : 하나라도 실패하면 모두 취소 (롤백)
    public int confirm(String username, Collection<Long> postIds) {
        if (postIds.isEmpty()) {
            throw new IllegalStateException("바구니가 비어 있습니다.");
        }
        Member member = memberRepository.findByUsername(username)
            .orElseThrow(() -> new IllegalStateException("회원이 존재하지 않습니다."));
        var orderedPostIds = new TreeSet<>(postIds);
        for (Long postId : orderedPostIds) {
            Post post = postRepository.findByIdForUpdate(postId)
                .orElseThrow(() -> new IllegalStateException("삭제된 모집글이 바구니에 있습니다."));
            if (!post.isRecruit()) {
                throw new IllegalStateException("모집글이 아닙니다 : " + post.getTitle());
            }
            if (enrollmentRepository.existsByMemberAndPost(member, post)) {
                throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle());
            }
            if (post.isFull()) { // 담을 때는 자리가 있었지만, 그사이 마감됐을 수 있다
                throw new IllegalStateException("정원이 마감되었습니다 : " + post.getTitle());
            }
            Enrollment enrollment = new Enrollment();
            enrollment.setMember(member);
            enrollment.setPost(post);
            enrollment.setCreatedAt(LocalDateTime.now());
            try {
                enrollmentRepository.saveAndFlush(enrollment);
            } catch (DataIntegrityViolationException e) {
                if (e.getMostSpecificCause() instanceof SQLException sql
                        && (sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState()))) {
                    throw new IllegalStateException("이미 신청한 모집글입니다 : " + post.getTitle(), e);
                }
                throw e;
            }
            post.setAppliedCount(post.getAppliedCount() + 1);
            postRepository.save(post); // ② UPDATE 신청 인원 + 1 (남은 자리 - 1)
            publishUpdate(post, member,
                "에 신청했습니다. (" + post.getAppliedCount() + "/" + post.getCapacity() + ")");
        }
        return orderedPostIds.size();
    }

    // [11주차] 연습 ① : 신청 취소 (본인 것만, 한 트랜잭션, 변경 감지)
    @Transactional // 삭제 + 인원 -1 을 한 트랜잭션으로
    public void cancel(Long enrollmentId, String username) {
        Enrollment enrollment = enrollmentRepository.findById(enrollmentId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "신청 내역이 없습니다."));

        // 본인 신청만 취소 (남의 것이면 403)
        if (!enrollment.getMember().getUsername().equals(username)) {
            throw new AccessDeniedException("본인 신청만 취소할 수 있습니다.");
        }

        Post post = enrollment.getPost();
        post.setAppliedCount(post.getAppliedCount() - 1); // save() 없이 변경 감지로 UPDATE

        enrollmentRepository.delete(enrollment); // DELETE 신청 내역
        publishUpdate(post, enrollment.getMember(), " 신청을 취소했습니다.");
    }
    private void publishUpdate(Post post, Member actor, String action) {
        eventPublisher.publishEvent(SeatMessage.from(post));

        String writer = post.getAuthor().getUsername();
        if (!writer.equals(actor.getUsername())) {
            eventPublisher.publishEvent(new Notification(
                    writer, actor.getName() + "님이 '" + post.getTitle() + "'" + action, post.getId()));
        }
    }
}
